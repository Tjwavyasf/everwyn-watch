package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.advancement.Advancement;
import net.minecraft.advancement.AdvancementDisplay;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.world.GameMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Notes how every advancement ("achievement") was earned, from this version on:
 * survival (legit), in creative/spectator, soon after creative (could be creative items), or given by a command.
 * Remembers when each player was last in creative or spectator (checked every second).
 * State: config/everwyn-watch-advancements.json.
 */
public final class AdvancementWatch {
    static volatile AdvancementWatch instance;
    /** Earned within this long after leaving creative counts as "maybe creative items". */
    private static final long AFTER_CREATIVE_MS = 2 * 3_600_000L;

    private final MinecraftServer server;
    private final EventLog events;
    private final Path file;
    private final Map<String, Long> lastCreative = new HashMap<>(); // lowercase name -> last time seen in creative/spectator
    private final Deque<JsonObject> log = new ArrayDeque<>();
    private final Map<String, JsonObject> latest = new HashMap<>(); // "name|advancement" -> entry
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Everwyn advancement save");
        t.setDaemon(true);
        return t;
    });
    private int ticks;
    private boolean dirty;
    private long started;

    AdvancementWatch(MinecraftServer server, EventLog events, Path file) {
        this.server = server;
        this.events = events;
        this.file = file;
        load();
        if (started == 0) started = System.currentTimeMillis();
    }

    /** Server thread, every tick. */
    void tick() {
        if (++ticks < 20) return;
        ticks = 0;
        long now = System.currentTimeMillis();
        synchronized (this) {
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                GameMode gm = p.interactionManager.getGameMode();
                if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) {
                    lastCreative.put(p.getGameProfile().getName().toLowerCase(Locale.ROOT), now);
                    dirty = true;
                }
            }
        }
        if (dirty && now % 60_000L < 1_000L) save(); // creative times saved about once a minute
    }

    /** From the advancement hook (server thread). */
    public static void earned(ServerPlayerEntity p, Advancement adv) {
        AdvancementWatch w = instance;
        if (w == null || p == null || adv == null) return;
        AdvancementDisplay d = adv.getDisplay();
        if (d == null) return; // recipes and hidden bookkeeping
        w.record(p, adv, d);
    }

    private synchronized void record(ServerPlayerEntity p, Advancement adv, AdvancementDisplay d) {
        String name = p.getGameProfile().getName();
        long now = System.currentTimeMillis();
        GameMode gm = p.interactionManager.getGameMode();
        String cmd = StaffLimits.runningCommand;
        Long lc = lastCreative.get(name.toLowerCase(Locale.ROOT));
        String how;
        if (cmd != null && cmd.trim().replaceFirst("^/", "").toLowerCase(Locale.ROOT).matches("(minecraft:)?advancement\\s.*")) how = "command";
        else if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) how = "creative";
        else if (lc != null && now - lc < AFTER_CREATIVE_MS) how = "after_creative";
        else how = "survival";
        JsonObject e = new JsonObject();
        e.addProperty("time", now);
        e.addProperty("player", name);
        e.addProperty("id", adv.getId().toString());
        e.addProperty("title", d.getTitle().getString());
        e.addProperty("desc", d.getDescription().getString());
        e.addProperty("frame", d.getFrame().getId());
        e.addProperty("how", how);
        e.addProperty("mode", gm.getName());
        if (lc != null) e.addProperty("minutesSinceCreative", Math.max(0, (now - lc) / 60_000L));
        if (how.equals("command")) e.addProperty("command", cmd.length() > 120 ? cmd.substring(0, 120) : cmd);
        log.addFirst(e);
        while (log.size() > 5000) log.pollLast();
        latest.put(key(name, adv.getId().toString()), e);
        dirty = true;
        save();
        if (!how.equals("survival")) {
            String text = name + " got \"" + d.getTitle().getString() + "\" " + describe(e);
            events.add("event", name, "Achievement check: " + text);
            Notifier.send("suspicious", "Achievement check: " + name, text, "trophy");
        }
    }

    static String describe(JsonObject e) {
        return switch (e.get("how").getAsString()) {
            case "command" -> "from a command (/" + (e.has("command") ? e.get("command").getAsString() : "advancement") + ")";
            case "creative" -> "while in " + e.get("mode").getAsString() + " mode";
            case "after_creative" -> e.get("minutesSinceCreative").getAsLong() + " minutes after being in creative (could be creative items)";
            default -> "in survival";
        };
    }

    private static String key(String name, String id) {
        return name.toLowerCase(Locale.ROOT) + "|" + id;
    }

    /** How a player earned an advancement, or null if it was before tracking started. */
    synchronized JsonObject how(String name, String id) {
        JsonObject e = latest.get(key(name, id));
        return e == null ? null : e.deepCopy();
    }

    synchronized long since() {
        return started;
    }

    /** Recent advancements for the app; onlyFlagged = only creative/command ones. */
    synchronized JsonObject json(boolean onlyFlagged, String player, int limit) {
        JsonObject o = new JsonObject();
        o.addProperty("since", started);
        JsonArray a = new JsonArray();
        int n = 0, flagged = 0;
        for (JsonObject e : log) {
            boolean f = !e.get("how").getAsString().equals("survival");
            if (f) flagged++;
            if (onlyFlagged && !f) continue;
            if (player != null && !player.isBlank() && !e.get("player").getAsString().equalsIgnoreCase(player)) continue;
            if (n++ >= limit) continue;
            JsonObject c = e.deepCopy();
            c.addProperty("text", describe(e));
            a.add(c);
        }
        o.addProperty("flagged", flagged);
        o.addProperty("total", log.size());
        o.add("entries", a);
        return o;
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            started = o.has("since") ? o.get("since").getAsLong() : 0;
            if (o.has("lastCreative")) o.getAsJsonObject("lastCreative").entrySet().forEach(e -> lastCreative.put(e.getKey(), e.getValue().getAsLong()));
            if (o.has("log")) for (var el : o.getAsJsonArray("log")) {
                JsonObject e = el.getAsJsonObject();
                log.addLast(e);
                latest.putIfAbsent(key(e.get("player").getAsString(), e.get("id").getAsString()), e);
            }
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Couldn't read {}", file, e);
        }
    }

    synchronized void save() {
        dirty = false;
        JsonObject o = new JsonObject();
        o.addProperty("since", started);
        JsonObject lc = new JsonObject();
        lastCreative.forEach(lc::addProperty);
        o.add("lastCreative", lc);
        JsonArray a = new JsonArray();
        log.forEach(e -> a.add(e.deepCopy()));
        o.add("log", a);
        String text = o.toString();
        io.execute(() -> {
            try {
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, text, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                EverwynWatch.LOG.warn("Couldn't save {}", file, e);
            }
        });
    }

    void stop() {
        save();
        io.shutdown();
    }
}
