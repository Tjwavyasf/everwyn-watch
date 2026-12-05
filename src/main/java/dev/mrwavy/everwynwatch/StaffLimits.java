package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.ParseResults;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.world.GameMode;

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
 * Each creative use lasts staffCreativeMinutes; when it runs out (or if they're in creative/spectator without a use,
 * however they got there) they're put back in survival. Limited staff can't hurt or kill other players at all.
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
    private final Map<String, Long> creativeUntil = new HashMap<>(); // name -> when their current creative use ends
    private final Map<String, Long> warned = new HashMap<>();
    private int ticks;
    /** The command running right now (set by the command hook), so other code can tell commands apart. */
    public static volatile String runningCommand;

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
        // moderator app logins are limited in game too (matched by their Minecraft name)
        return l.s.accounts.moderatorFor(name) != null;
    }

    private int limit(Kind k) {
        return Math.max(0, k == Kind.CREATIVE ? s.cfg.staffCreativePerDay : s.cfg.staffTeleportPerDay);
    }

    private void rollDay() {
        LocalDate now = LocalDate.now();
        if (!now.equals(day)) {
            day = now;
            uses.clear();
            creativeUntil.clear();
        }
    }

    /** Uses one if there's one left today. */
    synchronized boolean tryUse(String name, Kind k) {
        rollDay();
        int[] u = uses.computeIfAbsent(name.toLowerCase(Locale.ROOT), x -> new int[2]);
        if (u[k.ordinal()] >= limit(k)) return false;
        u[k.ordinal()]++;
        if (k == Kind.CREATIVE) startCreative(name);
        save();
        return true;
    }

    private void startCreative(String name) {
        long mins = Math.max(1, s.cfg.staffCreativeMinutes);
        creativeUntil.put(name.toLowerCase(Locale.ROOT), System.currentTimeMillis() + mins * 60_000L);
        warned.remove(name.toLowerCase(Locale.ROOT));
    }

    /** True while this player has a creative use running. */
    synchronized boolean inCreativeTime(String name) {
        Long until = creativeUntil.get(name.toLowerCase(Locale.ROOT));
        return until != null && until > System.currentTimeMillis();
    }

    /**
     * Server thread, every tick: limited staff in creative or spectator without a running creative use go back to survival,
     * whatever put them there (a command, F3+F4, another op, the app, a mod).
     */
    void tick() {
        if (++ticks < 20) return;
        ticks = 0;
        long now = System.currentTimeMillis();
        for (ServerPlayerEntity p : s.server.getPlayerManager().getPlayerList()) {
            GameMode gm = p.interactionManager.getGameMode();
            if (gm != GameMode.CREATIVE && gm != GameMode.SPECTATOR) continue;
            String name = p.getGameProfile().getName();
            if (!isLimited(name)) continue;
            String key = name.toLowerCase(Locale.ROOT);
            Long until;
            synchronized (this) {
                rollDay();
                until = creativeUntil.get(key);
            }
            if (until != null && until > now) {
                if (until - now <= 60_000L && !warned.containsKey(key)) {
                    warned.put(key, now);
                    p.sendMessage(Text.literal("Everwyn: 1 minute of creative left.").formatted(Formatting.GOLD), false);
                }
                continue;
            }
            int left = left(name, Kind.CREATIVE);
            p.changeGameMode(GameMode.SURVIVAL);
            p.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOW_FALLING, 200, 0, false, false, true)); // don't fall to their death
            String msg = left <= 0
                    ? "Creative limit reached for today (" + limit(Kind.CREATIVE) + " of " + limit(Kind.CREATIVE) + " used). You're back in survival. It resets at midnight."
                    : "Your creative time is up. You're back in survival. Creative uses left today: " + left + ".";
            p.sendMessage(Text.literal(msg).formatted(left <= 0 ? Formatting.RED : Formatting.GOLD), false);
            s.accounts.record(new Accounts.Account(name + " (in game)", Accounts.Role.HELPER), "staff_creative",
                    (until == null ? "was in " + gm.getName() + " without a creative use" : "creative time ran out") + ", put back in survival (" + left + " left today)");
            synchronized (this) {
                creativeUntil.remove(key);
                save();
            }
        }
    }

    /** Limited staff may never hurt or kill another player. Server thread. */
    static boolean mayHurt(ServerPlayerEntity attacker, ServerPlayerEntity victim) {
        if (attacker == victim) return true;
        if (!isLimited(attacker.getGameProfile().getName())) return true;
        StaffLimits l = instance;
        if (l != null) {
            String key = attacker.getGameProfile().getName().toLowerCase(Locale.ROOT);
            long now = System.currentTimeMillis();
            Long last = l.warned.get(key + "|pvp");
            if (last == null || now - last > 10_000L) {
                l.warned.put(key + "|pvp", now);
                attacker.sendMessage(Text.literal("Staff can't hurt or kill players.").formatted(Formatting.RED), true);
            }
        }
        return false;
    }

    /** "/gamemode creative Steve" from someone who isn't Steve. */
    static boolean targetsSomeoneElse(String command, String self) {
        String[] t = command.trim().replaceFirst("^/", "").split("\\s+");
        String first = t[0].toLowerCase(Locale.ROOT);
        int targetAt = first.endsWith("gmc") || first.endsWith("gmsp") ? 1 : 2;
        if (t.length <= targetAt) return false;
        String target = t[targetAt];
        return !(target.equalsIgnoreCase(self) || target.equals("@s"));
    }

    /** /kill, /damage and /execute ... run kill|damage aimed at someone (not just yourself). */
    static boolean isKillCommand(String command) {
        String c = " " + command.trim().replaceFirst("^/", "").toLowerCase(Locale.ROOT) + " ";
        String[] t = c.trim().split("\\s+");
        String first = t[0].contains(":") ? t[0].substring(t[0].indexOf(':') + 1) : t[0];
        if ((first.equals("kill") || first.equals("damage")) && t.length > 1 && !t[1].equals("@s")) return true;
        return first.equals("execute") && (c.contains(" run kill ") || c.contains(" run damage ") || c.contains(" run minecraft:kill ") || c.contains(" run minecraft:damage "));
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
            Accounts.Account who = new Accounts.Account(name + " (in game)", Accounts.Role.HELPER);
            if (isKillCommand(command)) {
                p.sendMessage(Text.literal("Staff can't kill or hurt players with commands.").formatted(Formatting.RED), false);
                l.s.accounts.record(who, "staff_kill", "tried to kill or hurt with a command: /" + command);
                return true;
            }
            String need = l.missingPermission(p.getGameProfile().getName(), parse, command);
            if (need != null) {
                p.sendMessage(Text.literal("Your staff permissions don't include /" + need + ". The owner can turn it on in the Everwyn App (Staff logins → What they can do).").formatted(Formatting.RED), false);
                l.s.accounts.record(who, "staff_command", "tried a command they aren't allowed: /" + command);
                return true;
            }
            Kind k = classify(command);
            if (k == null) return false;
            if (k == Kind.CREATIVE && targetsSomeoneElse(command, name)) {
                p.sendMessage(Text.literal("Staff can only put themselves in creative or spectator.").formatted(Formatting.RED), false);
                l.s.accounts.record(who, "staff_creative", "tried to put someone else in creative: /" + command);
                return true;
            }
            if (k == Kind.CREATIVE && l.inCreativeTime(name)) return false; // already in a creative use (e.g. switching creative <-> spectator)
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

    /**
     * In game, a moderator may use what every player may use, plus the operator commands that match the actions the
     * owner ticked for them in the app. Everything else (op, stop, fill, gamerule, execute...) is blocked.
     * Returns null if allowed, else the command name to show.
     */
    String missingPermission(String player, ParseResults<ServerCommandSource> parse, String command) {
        ServerCommandSource everyone = parse.getContext().getSource().withLevel(0);
        boolean normal = true;
        for (var n : parse.getContext().getNodes()) {
            if (!n.getNode().canUse(everyone)) { normal = false; break; }
        }
        if (normal) return null;
        String[] t = command.trim().replaceFirst("^/", "").toLowerCase(Locale.ROOT).split("\\s+");
        String cmd = t[0].contains(":") ? t[0].substring(t[0].indexOf(':') + 1) : t[0];
        String sub = t.length > 1 ? t[1] : "";
        WatchConfig.AccountEntry login = s.accounts.moderatorFor(player);
        Set<String> can = login != null ? s.accounts.helperActions(login.name) : Accounts.HELPER_ACTIONS;
        Set<String> needs = commandActions(cmd, sub);
        if (needs != null) for (String a : needs) if (can.contains(a)) return null;
        return cmd;
    }

    /** The app actions that allow an operator command (any one of them is enough), or null = never for moderators. */
    static Set<String> commandActions(String cmd, String sub) {
        if (GAMEMODE.contains(cmd)) return Set.of("gamemode");
        if (TELEPORT.contains(cmd)) return Set.of("tp_to_player", "tp_coords");
        return switch (cmd) {
            case "kick" -> Set.of("kick");
            case "ban", "ban-ip" -> Set.of("ban");
            case "pardon", "pardon-ip", "unban" -> Set.of("unban");
            case "banlist" -> Set.of("ban", "unban");
            case "whitelist" -> sub.equals("remove") || sub.equals("list") ? Set.of("unwhitelist") : null;
            case "give", "item" -> Set.of("give");
            case "clear" -> Set.of("clear_inventory");
            case "effect" -> sub.equals("clear") ? Set.of("clear_effects") : Set.of("heal");
            case "heal" -> Set.of("heal");
            case "feed" -> Set.of("feed");
            case "time" -> Set.of("time");
            case "weather" -> Set.of("weather");
            case "summon" -> Set.of("spawn_mob");
            case "say", "tellraw", "title" -> Set.of("broadcast");
            case "spawn" -> Set.of("to_spawn");
            case "ledger", "lg" -> sub.equals("rollback") || sub.equals("restore") ? Set.of("ledger_rollback") : Set.of("kick", "ban", "ledger_rollback", "unwhitelist"); // looking things up: any staff
            default -> null;
        };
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
        String target = req.has("player") ? req.get("player").getAsString() : "";
        String mc = s.accounts.mcName(login);
        if (!target.equalsIgnoreCase(mc))
            return "Moderators can only change their own game mode or move themselves. Ask the owner to put your Minecraft name on your login (Staff logins → What they can do). Right now it's " + mc + ".";
        login = mc;
        if (k == Kind.CREATIVE && inCreativeTime(login)) return null;
        if (tryUse(login, k)) return null;
        return "You've used " + what(k) + " " + limit(k) + " times today. It resets at midnight.";
    }

    synchronized JsonObject json() {
        rollDay();
        JsonObject o = new JsonObject();
        o.addProperty("creativePerDay", s.cfg.staffCreativePerDay);
        o.addProperty("teleportPerDay", s.cfg.staffTeleportPerDay);
        o.addProperty("creativeMinutes", s.cfg.staffCreativeMinutes);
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
            if (o.has("creativeUntil")) for (var e : o.getAsJsonObject("creativeUntil").entrySet()) creativeUntil.put(e.getKey(), e.getValue().getAsLong());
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
            JsonObject cu = new JsonObject();
            creativeUntil.forEach(cu::addProperty);
            o.add("creativeUntil", cu);
            Files.writeString(file, o.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't save {}", file, e);
        }
    }
}
