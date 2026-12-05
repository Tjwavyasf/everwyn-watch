package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.world.GameMode;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Jail: a jailed player can join but is held in one spot (the jail spot, or where they stood), in adventure mode,
 * can't break, place, use or attack anything, can't be hurt and can't use commands (except private messages).
 * Works for offline players too (it starts when they join). Saved to config/everwyn-watch-jail.json.
 */
public final class Jail {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /** Commands a jailed player may still use. */
    private static final Set<String> ALLOWED_COMMANDS = Set.of("msg", "tell", "w", "r", "me", "calling", "callings");

    static volatile Jail instance;

    /** One jailed player. Positions are {dim, x, y, z}. */
    static final class Entry {
        String name, uuid, by, reason;
        long since, until; // until 0 = until let out
        Spot back;         // where they were when jailed (they go back there when let out)
        Spot at;           // where they're held when there's no jail spot
        String mode;       // their game mode before jail
    }

    static final class Spot {
        String dim;
        double x, y, z;
        float yaw;

        static Spot of(ServerPlayerEntity p) {
            Spot s = new Spot();
            s.dim = p.getWorld().getRegistryKey().getValue().toString();
            s.x = p.getX();
            s.y = p.getY();
            s.z = p.getZ();
            s.yaw = p.getYaw();
            return s;
        }

        JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("dim", dim);
            o.addProperty("x", (int) Math.floor(x));
            o.addProperty("y", (int) Math.floor(y));
            o.addProperty("z", (int) Math.floor(z));
            return o;
        }
    }

    private static final class Data {
        Spot spot;
        List<Entry> jailed = new ArrayList<>();
    }

    private final MinecraftServer server;
    private final EventLog events;
    private final Path file;
    private Data data = new Data();
    private final Map<UUID, Entry> byId = new LinkedHashMap<>();
    private int ticks;

    Jail(MinecraftServer server, EventLog events, Path file) {
        this.server = server;
        this.events = events;
        this.file = file;
        load();
    }

    // ------------------------------------------------------------------ actions (server thread)

    String jail(String name, String reason, double hours, String by) {
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(name);
        GameProfile gp = p != null ? p.getGameProfile() : AdminActions.profileByName(server, name);
        if (gp == null || gp.getId() == null) throw new IllegalArgumentException("Never seen a player called " + name);
        if (byId.containsKey(gp.getId())) throw new IllegalArgumentException(gp.getName() + " is already in jail");
        Entry e = new Entry();
        e.name = gp.getName();
        e.uuid = gp.getId().toString();
        e.by = by;
        e.reason = reason == null || reason.isBlank() ? null : reason.replaceAll("\\p{Cntrl}", "").trim();
        if (e.reason != null && e.reason.length() > 150) e.reason = e.reason.substring(0, 150);
        e.since = System.currentTimeMillis();
        if (hours > 0) e.until = e.since + (long) (Math.min(hours, 24 * 365) * 3_600_000L);
        data.jailed.add(e);
        byId.put(gp.getId(), e);
        if (p != null) start(p, e);
        save();
        events.add("event", e.name, e.name + " was put in jail by " + by + (e.reason != null ? " (" + e.reason + ")" : ""));
        return "Put " + e.name + " in jail" + (e.until > 0 ? " for " + timeText(e.until - e.since) : " until you let them out")
                + (p == null ? ". It starts when they join." : "");
    }

    String release(String name, String why) {
        Entry e = find(name);
        if (e == null) throw new IllegalArgumentException(name + " isn't in jail");
        data.jailed.remove(e);
        byId.remove(UUID.fromString(e.uuid));
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(UUID.fromString(e.uuid));
        if (p != null) {
            GameMode m = e.mode != null ? GameMode.byName(e.mode, GameMode.SURVIVAL) : GameMode.SURVIVAL;
            p.changeGameMode(m);
            Spot to = e.back != null ? e.back : null;
            ServerWorld w = to != null ? world(to.dim) : null;
            if (w != null) p.teleport(w, to.x, to.y, to.z, to.yaw, p.getPitch());
            else {
                ServerWorld ow = server.getOverworld();
                var sp = ow.getSpawnPos();
                p.teleport(ow, sp.getX() + .5, sp.getY(), sp.getZ() + .5, p.getYaw(), p.getPitch());
            }
            p.sendMessage(Text.literal("You're out of jail. Play nice!").formatted(Formatting.GREEN), false);
        }
        save();
        events.add("event", e.name, e.name + " was let out of jail (" + why + ")");
        return "Let " + e.name + " out of jail" + (p == null ? " (they're offline)" : "");
    }

    /** Sets the jail spot. Players already in jail are moved there. */
    String setSpot(String dim, double x, double y, double z) {
        if (world(dim) == null) throw new IllegalArgumentException("Unknown world");
        Spot s = new Spot();
        s.dim = dim;
        s.x = Math.floor(x) + .5;
        s.y = y;
        s.z = Math.floor(z) + .5;
        data.spot = s;
        save();
        return "The jail is now at " + (int) Math.floor(x) + ", " + (int) Math.floor(y) + ", " + (int) Math.floor(z);
    }

    String clearSpot() {
        data.spot = null;
        save();
        return "No jail spot: jailed players are frozen where they stand";
    }

    // ------------------------------------------------------------------ game hooks (server thread)

    static boolean isJailed(net.minecraft.entity.player.PlayerEntity p) {
        Jail j = instance;
        return j != null && p instanceof ServerPlayerEntity && j.byId.containsKey(p.getUuid());
    }

    /** Called by the command hook. True = stop this command. */
    public static boolean blocksCommand(ServerPlayerEntity p, String command) {
        if (command == null || !isJailed(p)) return false;
        String root = command.trim().split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (root.startsWith("/")) root = root.substring(1);
        if (ALLOWED_COMMANDS.contains(root)) return false;
        p.sendMessage(Text.literal("You can't use commands in jail.").formatted(Formatting.RED), false);
        return true;
    }

    void onJoin(ServerPlayerEntity p) {
        Entry e = byId.get(p.getUuid());
        if (e == null) return;
        if (!e.name.equals(p.getGameProfile().getName())) e.name = p.getGameProfile().getName();
        start(p, e);
        save();
    }

    void tick() {
        ticks++;
        if (byId.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Entry e : new ArrayList<>(byId.values())) {
            if (e.until > 0 && now >= e.until) {
                release(e.name, "time's up");
                continue;
            }
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(UUID.fromString(e.uuid));
            if (p == null || p.isDead() || p.isRemoved()) continue;
            if (p.interactionManager.getGameMode() != GameMode.ADVENTURE) p.changeGameMode(GameMode.ADVENTURE);
            Spot t = data.spot != null ? data.spot : e.at;
            if (t == null) {
                e.at = Spot.of(p);
                t = e.at;
            }
            ServerWorld w = world(t.dim);
            if (w != null && (p.getWorld() != w || p.squaredDistanceTo(t.x, t.y, t.z) > 0.36)) {
                if (p.hasVehicle()) p.stopRiding();
                p.teleport(w, t.x, t.y, t.z, p.getYaw(), p.getPitch());
                p.fallDistance = 0;
            }
            if (ticks % 40 == 0) {
                String left = e.until > 0 ? " · " + timeText(e.until - now) + " left" : "";
                p.sendMessage(Text.literal("You're in jail" + left).formatted(Formatting.RED), true);
            }
        }
    }

    private void start(ServerPlayerEntity p, Entry e) {
        if (e.back == null) e.back = Spot.of(p);
        if (e.at == null) e.at = Spot.of(p);
        if (e.mode == null) e.mode = p.interactionManager.getGameMode().getName();
        p.changeGameMode(GameMode.ADVENTURE);
        p.sendMessage(Text.literal("You're in jail" + (e.reason != null ? ": " + e.reason : "") + ".").formatted(Formatting.RED, Formatting.BOLD), false);
        p.sendMessage(Text.literal(e.until > 0 ? "You'll be let out in " + timeText(e.until - System.currentTimeMillis()) + "." : "A staff member will let you out.").formatted(Formatting.GRAY), false);
    }

    // ------------------------------------------------------------------ for the app

    synchronized JsonObject json() {
        JsonObject o = new JsonObject();
        if (data.spot != null) o.add("spot", data.spot.json());
        JsonArray arr = new JsonArray();
        for (Entry e : data.jailed) {
            JsonObject j = new JsonObject();
            j.addProperty("name", e.name);
            j.addProperty("by", e.by);
            if (e.reason != null) j.addProperty("reason", e.reason);
            j.addProperty("since", e.since);
            if (e.until > 0) j.addProperty("until", e.until);
            arr.add(j);
        }
        o.add("jailed", arr);
        return o;
    }

    // ------------------------------------------------------------------ helpers

    private Entry find(String name) {
        for (Entry e : data.jailed) if (e.name.equalsIgnoreCase(name.trim())) return e;
        return null;
    }

    private ServerWorld world(String dim) {
        for (ServerWorld w : server.getWorlds()) if (w.getRegistryKey().getValue().toString().equals(dim)) return w;
        return null;
    }

    static String timeText(long ms) {
        long m = Math.max(1, (ms + 59_999) / 60_000);
        if (m < 60) return m + " minute" + (m == 1 ? "" : "s");
        long h = (m + 30) / 60;
        if (h < 48) return h + " hour" + (h == 1 ? "" : "s");
        long d = (h + 12) / 24;
        return d + " days";
    }

    private void load() {
        if (!Files.exists(file)) return;
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Data d = GSON.fromJson(r, Data.class);
            if (d != null) data = d;
            if (data.jailed == null) data.jailed = new ArrayList<>();
            for (Entry e : data.jailed) byId.put(UUID.fromString(e.uuid), e);
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not read {}", file, e);
        }
    }

    private synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(data, w);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not save {}", file, e);
        }
    }
}
