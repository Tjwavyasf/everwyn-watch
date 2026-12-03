package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.ParseResults;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Daily limits for staff: going into creative/spectator and teleporting, each a few times a day
 * (default 2). Applies in game to the Minecraft names in the config's limitedStaff list (their
 * /gamemode and /tp commands, F3+F4 included) and in the app to moderator logins. Every use and every
 * blocked try goes in the app's activity log. Counts reset at midnight (server time).
 */
public final class StaffLimits {
    enum Kind { CREATIVE, TELEPORT }

    static volatile StaffLimits instance;
    private static final Set<String> GAMEMODE = Set.of("gamemode", "gm", "gmc", "gmsp", "gms", "gma");
    private static final Set<String> TELEPORT = Set.of("tp", "teleport", "tphere", "tppos", "tpo", "tpall");

    private final Services s;
    private final Path file;
    private LocalDate day = LocalDate.now();
    private final Map<String, int[]> uses = new HashMap<>(); // name -> [creative, teleport]

    StaffLimits(Services s, Path file) {
        this.s = s;
        this.file = file;
        load();
    }

    /** What kind of limited command this is, or null. Survival/adventure gamemode changes are free. */
    static Kind classify(String command) {
        String[] t = command.trim().replaceFirst("^/", "").toLowerCase(Locale.ROOT).split("\\s+");
        if (t.length == 0) return null;
        String cmd = t[0].contains(":") ? t[0].substring(t[0].indexOf(':') + 1) : t[0];
        if (TELEPORT.contains(cmd)) return Kind.TELEPORT;
        if (cmd.equals("gmc") || cmd.equals("gmsp")) return Kind.CREATIVE;
        if (GAMEMODE.contains(cmd)) {
            for (int i = 1; i < t.length; i++) {
                String a = t[i];
                if (a.equals("creative") || a.equals("spectator") || a.equals("c") || a.equals("sp") || a.equals("1") || a.equals("3")) return Kind.CREATIVE;
            }
        }
        return null;
    }

    static boolean isLimited(String name) {
        StaffLimits l = instance;
        if (l == null || name == null) return false;
        for (String n : l.s.cfg.limitedStaff) if (n.equalsIgnoreCase(name)) return true;
        return false;
    }

    private int limit(Kind k) {
        return Math.max(0, k == Kind.CREATIVE ? s.cfg.staffCreativePerDay : s.cfg.staffTeleportPerDay);
    }

    private void rollDay() {
        LocalDate now = LocalDate.now();
        if (!now.equals(day)) {
            day = now;
            uses.clear();
        }
    }

    /** Uses one if there's one left today. */
    synchronized boolean tryUse(String name, Kind k) {
        rollDay();
        int[] u = uses.computeIfAbsent(name.toLowerCase(Locale.ROOT), x -> new int[2]);
        if (u[k.ordinal()] >= limit(k)) return false;
        u[k.ordinal()]++;
        save();
        return true;
    }

    synchronized int left(String name, Kind k) {
        rollDay();
        int[] u = uses.get(name.toLowerCase(Locale.ROOT));
        return Math.max(0, limit(k) - (u == null ? 0 : u[k.ordinal()]));
    }

    private static String what(Kind k) {
        return k == Kind.CREATIVE ? "creative" : "teleport";
    }

    /** Called by the command hook. True = stop this command. Server thread; must never throw. */
    public static boolean blocked(ParseResults<ServerCommandSource> parse, String command) {
        try {
            StaffLimits l = instance;
            if (l == null || parse == null) return false;
            ServerPlayerEntity p = parse.getContext().getSource().getPlayer();
            if (p == null) return false;
            String name = p.getGameProfile().getName();
            if (!isLimited(name)) return false;
            if (parse.getContext().getNodes().isEmpty() || parse.getReader().canRead()) return false; // won't run anyway (typo / no permission)
            Kind k = classify(command);
            if (k == null) return false;
            Accounts.Account who = new Accounts.Account(name + " (in game)", Accounts.Role.HELPER);
            if (l.tryUse(name, k)) {
                int left = l.left(name, k);
                p.sendMessage(Text.literal("Everwyn: " + what(k) + " uses left today: " + left).formatted(Formatting.GOLD), false);
                l.s.accounts.record(who, "staff_" + what(k), "used " + what(k) + " in game: /" + command + " (" + left + " left today)");
                return false;
            }
            p.sendMessage(Text.literal("You've used " + what(k) + " " + l.limit(k) + " times today. It resets at midnight.").formatted(Formatting.RED), false);
            l.s.accounts.record(who, "staff_" + what(k), "tried to use " + what(k) + " again but has none left today: /" + command);
            return true;
        } catch (Throwable t) {
            EverwynWatch.LOG.debug("Staff limit check failed", t);
            return false;
        }
    }

    /** App: kind of a moderator action, or null if it isn't limited. */
    static Kind kindOf(JsonObject req) {
        String a = req.has("action") ? req.get("action").getAsString() : "";
        if (a.equals("tp_to_player") || a.equals("tp_coords") || a.equals("to_spawn")) return Kind.TELEPORT;
        if (a.equals("gamemode")) {
            String m = req.has("mode") ? req.get("mode").getAsString().toLowerCase(Locale.ROOT) : "";
            return m.equals("creative") || m.equals("spectator") ? Kind.CREATIVE : null;
        }
        return null;
    }

    /** App moderators: null if allowed (and counted), else the message to show. */
    String checkApp(String login, JsonObject req) {
        Kind k = kindOf(req);
        if (k == null) return null;
        if (tryUse(login, k)) return null;
        return "You've used " + what(k) + " " + limit(k) + " times today. It resets at midnight.";
    }

    synchronized JsonObject json() {
        rollDay();
        JsonObject o = new JsonObject();
        o.addProperty("creativePerDay", s.cfg.staffCreativePerDay);
        o.addProperty("teleportPerDay", s.cfg.staffTeleportPerDay);
        JsonArray names = new JsonArray();
        s.cfg.limitedStaff.forEach(names::add);
        o.add("staff", names);
        JsonObject today = new JsonObject();
        uses.forEach((n, u) -> {
            JsonObject x = new JsonObject();
            x.addProperty("creative", u[0]);
            x.addProperty("teleport", u[1]);
            today.add(n, x);
        });
        o.add("today", today);
        return o;
    }

    synchronized String addStaff(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_]{3,16}")) throw new IllegalArgumentException("Enter their Minecraft name");
        if (isLimited(name)) throw new IllegalArgumentException(name + " is already on the list");
        s.cfg.limitedStaff.add(name);
        s.cfg.save();
        return name + " can now use creative " + s.cfg.staffCreativePerDay + " and teleport " + s.cfg.staffTeleportPerDay + " times a day";
    }

    synchronized String removeStaff(String name) {
        if (!s.cfg.limitedStaff.removeIf(n -> n.equalsIgnoreCase(name))) throw new IllegalArgumentException(name + " isn't on the list");
        s.cfg.save();
        return name + " is no longer limited";
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!LocalDate.now().toString().equals(o.has("day") ? o.get("day").getAsString() : "")) return;
            for (var e : o.getAsJsonObject("uses").entrySet()) {
                JsonObject u = e.getValue().getAsJsonObject();
                uses.put(e.getKey(), new int[]{u.get("creative").getAsInt(), u.get("teleport").getAsInt()});
            }
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't read {}", file, e);
        }
    }

    private void save() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("day", day.toString());
            JsonObject all = new JsonObject();
            uses.forEach((n, u) -> {
                JsonObject x = new JsonObject();
                x.addProperty("creative", u[0]);
                x.addProperty("teleport", u[1]);
                all.add(n, x);
            });
            o.add("uses", all);
            Files.writeString(file, o.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't save {}", file, e);
        }
    }
}
