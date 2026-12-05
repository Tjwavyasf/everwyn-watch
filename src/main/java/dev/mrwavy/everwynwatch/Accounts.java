package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Set;

/**
 * Logins. The token in the config is the owner (you). Helpers get their own
 * tokens with limited powers, and every action is written to an audit log.
 */
final class Accounts {
    enum Role { OWNER, ADMIN, HELPER, VIEWER }

    record Account(String name, Role role) {}

    /**
     * What a moderator ("helper" in the config) may do: watch the map and players, check Ledger, kick and unwhitelist,
     * plus creative/spectator and teleporting a few times a day (counted by StaffLimits). No give, heal, inventory edits or anything else. Admins and the owner may do everything
     * (except managing logins: owner only).
     */
    static final Set<String> HELPER_ACTIONS = Set.of("kick", "unwhitelist", "gamemode", "tp_to_player", "tp_coords", "to_spawn");
    static final Set<String> OWNER_ONLY = Set.of("account_add", "account_remove", "account_role", "account_reset_device", "account_perms", "admin_name", "pack_undo", "kill", "smite");
    /** What the owner may switch on for a moderator, login by login (the checkboxes in the app). */
    static final Set<String> GRANTABLE = Set.of(
            "kick", "ban", "unban", "unwhitelist", "message", "broadcast", "heal", "feed", "clear_effects", "gamemode",
            "tp_to_player", "tp_coords", "to_spawn", "give", "clear_inventory", "inv_move", "inv_give_to", "inv_delete", "restore_death",
            "time", "weather", "clear_hostiles", "clear_all_hostiles", "clear_items", "spawn_mob", "tame_entity", "remove_entity",
            "package", "wave_create", "wave_cancel", "waypoint_add", "waypoint_delete", "waypoint_share", "territory_save", "territory_delete",
            "schematic_place", "schematic_undo", "ledger_rollback", "jail", "unjail", "jail_spot", "chest_undo",
            "lore_post", "lore_war", "lore_end_war", "lore_heart", "lore_calm",
            "story_start", "story_edit", "story_end", "story_calling_save", "story_calling_delete", "story_calling_move", "story_send", "story_cancel", "story_judge", "story_clear_used",
            "schedule_add", "schedule_remove", "schedule_run", "alert_trust", "alert_untrust");

    private final WatchConfig cfg;
    private final Path auditFile;
    private final Deque<JsonObject> audit = new ArrayDeque<>();

    Accounts(WatchConfig cfg, Path auditFile) {
        this.cfg = cfg;
        this.auditFile = auditFile;
        loadAudit();
    }

    /** Who this token belongs to, or null. */
    synchronized Account auth(String token) {
        if (token == null || token.isEmpty()) return null;
        byte[] given = token.getBytes(StandardCharsets.UTF_8);
        if (MessageDigest.isEqual(given, cfg.token.getBytes(StandardCharsets.UTF_8))) return new Account(cfg.adminName == null || cfg.adminName.isBlank() ? "Owner" : cfg.adminName, Role.OWNER);
        for (WatchConfig.AccountEntry a : cfg.accounts) {
            if (a.token != null && MessageDigest.isEqual(given, a.token.getBytes(StandardCharsets.UTF_8))) {
                return new Account(a.name, role(a.role));
            }
        }
        return null;
    }

    /**
     * One person per login. Each login (not the owner's) locks to the first device that uses it; any other device is
     * refused until the owner resets it. Returns null if fine, else the message for the app.
     */
    synchronized String checkDevice(Account a, String device, String ip) {
        if (a.role() == Role.OWNER) return null;
        if (device == null || !device.matches("[A-Za-z0-9-]{16,64}")) return "Please reload the app (it needs updating).";
        for (WatchConfig.AccountEntry e : cfg.accounts) {
            if (!e.name.equalsIgnoreCase(a.name())) continue;
            if (e.device == null || e.device.isEmpty()) {
                e.device = device;
                e.deviceSince = System.currentTimeMillis();
                cfg.save();
                record(a, "device", "login locked to its first device (" + ip + ")");
                return null;
            }
            if (e.device.equals(device)) return null;
            long now = System.currentTimeMillis();
            e.blockedTries++;
            boolean tell = now - e.lastBlocked > 10 * 60_000L;
            e.lastBlocked = now;
            e.lastBlockedIp = ip;
            if (tell) {
                cfg.save();
                record(a, "device", "someone tried this login on another device (" + ip + "). Refused.");
                Notifier.send("suspicious", "Login shared? " + a.name(), "Someone tried the login \"" + a.name() + "\" on a second device (" + ip + "). It was refused.", "lock");
            }
            return "This login is already used on another device. One person per login. Ask the owner if you got a new phone.";
        }
        return null;
    }

    synchronized String resetDevice(String name) {
        for (WatchConfig.AccountEntry e : cfg.accounts) {
            if (!e.name.equalsIgnoreCase(name)) continue;
            e.device = null;
            e.deviceSince = 0;
            e.blockedTries = 0;
            cfg.save();
            return e.name + " can now be used on a new device (the next one that logs in)";
        }
        throw new IllegalArgumentException("No login called " + name);
    }

    boolean allowed(Account a, String action) {
        if (OWNER_ONLY.contains(action)) return a.role() == Role.OWNER;
        return switch (a.role()) {
            case OWNER, ADMIN -> true;
            case HELPER -> helperActions(a.name()).contains(action);
            case VIEWER -> false;
        };
    }

    /** A moderator's actions: what the owner ticked for them, or the standard set. */
    synchronized Set<String> helperActions(String name) {
        for (WatchConfig.AccountEntry e : cfg.accounts) {
            if (!e.name.equalsIgnoreCase(name)) continue;
            if (e.allow == null) return HELPER_ACTIONS;
            Set<String> s = new java.util.TreeSet<>();
            for (String x : e.allow) if (GRANTABLE.contains(x)) s.add(x);
            return s;
        }
        return HELPER_ACTIONS;
    }

    JsonObject describe(Account a) {
        JsonObject me = new JsonObject();
        me.addProperty("name", a.name());
        me.addProperty("role", a.role().name().toLowerCase(Locale.ROOT));
        JsonArray can = new JsonArray();
        if (a.role() == Role.OWNER || a.role() == Role.ADMIN) can.add("*");
        else if (a.role() == Role.HELPER) helperActions(a.name()).forEach(can::add);
        me.add("can", can);
        return me;
    }

    /** The moderator login that belongs to this Minecraft player (by their Minecraft name, else the login name), or null. */
    synchronized WatchConfig.AccountEntry moderatorFor(String player) {
        if (player == null) return null;
        for (WatchConfig.AccountEntry e : cfg.accounts)
            if (role(e.role) == Role.HELPER && e.mc != null && e.mc.equalsIgnoreCase(player)) return e;
        for (WatchConfig.AccountEntry e : cfg.accounts)
            if (role(e.role) == Role.HELPER && (e.mc == null || e.mc.isBlank()) && e.name != null && e.name.equalsIgnoreCase(player)) return e;
        return null;
    }

    /** A moderator login's Minecraft name. */
    synchronized String mcName(String login) {
        for (WatchConfig.AccountEntry e : cfg.accounts)
            if (e.name.equalsIgnoreCase(login)) return e.mc != null && !e.mc.isBlank() ? e.mc : e.name;
        return login;
    }

    /** Owner: sets which actions a moderator login may use. */
    synchronized String setPerms(String name, JsonArray actions, String mc) {
        for (WatchConfig.AccountEntry e : cfg.accounts) {
            if (!e.name.equalsIgnoreCase(name)) continue;
            if (role(e.role) != Role.HELPER) throw new IllegalArgumentException(e.name + " isn't a moderator. Admins can already do everything, viewers can only look.");
            java.util.List<String> list = new java.util.ArrayList<>();
            for (JsonElement el : actions) {
                String x = el.getAsString();
                if (GRANTABLE.contains(x) && !list.contains(x)) list.add(x);
            }
            java.util.Collections.sort(list);
            e.allow = list;
            if (mc != null) {
                mc = mc.trim();
                if (!mc.isEmpty() && !mc.matches("[A-Za-z0-9_]{3,16}")) throw new IllegalArgumentException("That isn't a Minecraft name");
                e.mc = mc.isEmpty() || mc.equalsIgnoreCase(e.name) ? null : mc;
            }
            cfg.save();
            return e.name + " can now use " + list.size() + " moderator action" + (list.size() == 1 ? "" : "s");
        }
        throw new IllegalArgumentException("No login called " + name);
    }

    /** Creates a login and returns its token (shown once). */
    synchronized String add(String name, String roleName) {
        name = name == null ? "" : name.replaceAll("[^A-Za-z0-9_ .-]", "").trim();
        if (name.isEmpty() || name.length() > 24) throw new IllegalArgumentException("Give the login a short name (letters and numbers)");
        if (name.equalsIgnoreCase("owner") || name.equalsIgnoreCase(cfg.adminName)) throw new IllegalArgumentException("Pick a different name");
        for (WatchConfig.AccountEntry a : cfg.accounts) {
            if (a.name.equalsIgnoreCase(name)) throw new IllegalArgumentException("There's already a login called " + name);
        }
        Role role = role(roleName);
        if (role == Role.OWNER) role = Role.ADMIN;
        if (cfg.accounts.size() >= 30) throw new IllegalArgumentException("Too many logins");
        WatchConfig.AccountEntry e = new WatchConfig.AccountEntry();
        e.name = name;
        e.role = role.name().toLowerCase(Locale.ROOT);
        e.token = randomToken();
        e.created = System.currentTimeMillis();
        cfg.accounts.add(e);
        cfg.save();
        return e.token;
    }

    synchronized String remove(String name) {
        boolean removed = cfg.accounts.removeIf(a -> a.name.equalsIgnoreCase(name));
        if (!removed) throw new IllegalArgumentException("No login called " + name);
        cfg.save();
        return "Removed login " + name;
    }

    /** Changes what a login can do without changing its password. */
    synchronized String setRole(String name, String roleName) {
        Role role = role(roleName);
        if (role == Role.OWNER) role = Role.ADMIN;
        for (WatchConfig.AccountEntry a : cfg.accounts) {
            if (a.name.equalsIgnoreCase(name)) {
                a.role = role.name().toLowerCase(Locale.ROOT);
                cfg.save();
                return a.name + " is now " + (role == Role.HELPER ? "a moderator" : role == Role.ADMIN ? "an admin" : "a viewer");
            }
        }
        throw new IllegalArgumentException("No login called " + name);
    }

    synchronized JsonArray list() {
        JsonArray arr = new JsonArray();
        for (WatchConfig.AccountEntry a : cfg.accounts) {
            JsonObject o = new JsonObject();
            o.addProperty("name", a.name);
            o.addProperty("role", a.role);
            o.addProperty("created", a.created);
            o.addProperty("locked", a.device != null && !a.device.isEmpty());
            if (role(a.role) == Role.HELPER) {
                o.addProperty("mc", a.mc != null && !a.mc.isBlank() ? a.mc : a.name);
                JsonArray allow = new JsonArray();
                helperActions(a.name).forEach(allow::add);
                o.add("allow", allow);
            }
            if (a.deviceSince > 0) o.addProperty("deviceSince", a.deviceSince);
            if (a.blockedTries > 0) {
                o.addProperty("blockedTries", a.blockedTries);
                o.addProperty("lastBlocked", a.lastBlocked);
            }
            arr.add(o);
        }
        return arr;
    }

    synchronized void record(Account who, String action, String result) {
        JsonObject e = new JsonObject();
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("who", who.name());
        e.addProperty("role", who.role().name().toLowerCase(Locale.ROOT));
        e.addProperty("action", action);
        e.addProperty("result", result);
        audit.addLast(e);
        while (audit.size() > 1000) audit.pollFirst();
        saveAudit();
    }

    synchronized JsonArray auditLog(int max) {
        JsonArray arr = new JsonArray();
        int skip = Math.max(0, audit.size() - max);
        int i = 0;
        for (JsonObject e : audit) {
            if (i++ >= skip) arr.add(e);
        }
        return arr;
    }

    static Role role(String s) {
        if (s == null) return Role.VIEWER;
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "admin" -> Role.ADMIN;
            case "helper", "mod", "moderator" -> Role.HELPER;
            case "owner" -> Role.OWNER;
            default -> Role.VIEWER;
        };
    }

    private static String randomToken() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
        return sb.toString();
    }

    private void loadAudit() {
        if (!Files.exists(auditFile)) return;
        try (Reader r = Files.newBufferedReader(auditFile, StandardCharsets.UTF_8)) {
            for (JsonElement el : JsonParser.parseReader(r).getAsJsonArray()) audit.addLast(el.getAsJsonObject());
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not read {}", auditFile, e);
        }
    }

    private void saveAudit() {
        JsonArray arr = new JsonArray();
        audit.forEach(arr::add);
        try {
            Files.createDirectories(auditFile.getParent());
            try (Writer w = Files.newBufferedWriter(auditFile, StandardCharsets.UTF_8)) {
                new Gson().toJson(arr, w);
            }
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not save {}", auditFile, e);
        }
    }
}
