package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Watches Ledger's new records once a minute and raises an alert when someone
 * takes from a chest another player placed, breaks a lot of blocks another player placed,
 * or kills another player's pet. Players on the same FTB team, or marked as sharing, are skipped.
 * Alerts are kept in config/everwyn-watch-alerts.json and sent as phone notifications.
 */
final class Suspicious {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long WINDOW_MS = 15 * 60_000L;
    private static final Pattern OWNER = Pattern.compile("Owner:\\[I;\\s*(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+)\\]");
    private static final Pattern CUSTOM_NAME = Pattern.compile("CustomName:'\\{\"text\":\"([^\"]{1,40})\"");

    private final MinecraftServer server;
    private final WatchConfig cfg;
    private final LedgerBridge ledger;
    private final Path file;
    /** The lore keeper, told about each crime so feuds between peoples can grow. */
    volatile Lore lore;
    private final Deque<JsonObject> alerts = new ArrayDeque<>();
    private long lastActionId;
    private long nextAlertId = 1;
    private ScheduledExecutorService exec;
    private volatile String problem;

    Suspicious(MinecraftServer server, WatchConfig cfg, LedgerBridge ledger, Path file) {
        this.server = server;
        this.cfg = cfg;
        this.ledger = ledger;
        this.file = file;
        load();
    }

    void start() {
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Everwyn suspicious activity");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(() -> {
            try {
                scan();
                problem = null;
            } catch (Throwable e) {
                problem = e.getMessage();
                EverwynWatch.LOG.debug("Suspicious activity check failed", e);
            }
        }, 45, 60, TimeUnit.SECONDS);
    }

    void stop() {
        if (exec != null) exec.shutdownNow();
        save();
    }

    /* ---------------- the check ---------------- */

    private record Hit(String kind, String who, String victim) {}

    private static final class Bucket {
        int count;
        final Set<String> spots = new HashSet<>();
        final Map<String, Integer> items = new HashMap<>();
        String dim;
        int x, y, z;
        long lastId;
    }

    private void scan() throws Exception {
        if (!cfg.suspiciousAlerts || !"ready".equals(ledger.status())) return;
        Map<Hit, Bucket> found = ledger.read((c, t) -> {
            Map<Hit, Bucket> out = new HashMap<>();
            long max;
            try (ResultSet rs = c.createStatement().executeQuery("SELECT MAX(id) FROM " + t.get("actions"))) {
                max = rs.next() ? rs.getLong(1) : 0;
            }
            if (lastActionId == 0 || lastActionId > max) { // first run: only watch from now on
                lastActionId = max;
                save();
                return out;
            }
            if (max <= lastActionId) return out;
            int brk = ledger.actionId(c, t, "block-break"), rem = ledger.actionId(c, t, "item-remove"), kill = ledger.actionId(c, t, "entity-kill");
            String sql = "SELECT a.id, a.action_id, a.x, a.y, a.z, a.world_id, w.identifier, p.player_name, o.identifier, oo.identifier, a.extra_data "
                    + "FROM " + t.get("actions") + " a JOIN " + t.get("worlds") + " w ON w.id = a.world_id "
                    + "JOIN " + t.get("players") + " p ON p.id = a.player_id "
                    + "JOIN " + t.get("objectidentifiers") + " o ON o.id = a.object_id "
                    + "JOIN " + t.get("objectidentifiers") + " oo ON oo.id = a.old_object_id "
                    + "WHERE a.id > ? AND a.id <= ? AND a.action_id IN (?, ?, ?) ORDER BY a.id LIMIT 5000";
            long upTo = max;
            Map<String, Optional<String>> placers = new HashMap<>();
            try (PreparedStatement st = c.prepareStatement(sql)) {
                st.setLong(1, lastActionId);
                st.setLong(2, max);
                st.setInt(3, brk); st.setInt(4, rem); st.setInt(5, kill);
                int rows = 0;
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        rows++;
                        long id = rs.getLong(1);
                        upTo = id;
                        int action = rs.getInt(2), x = rs.getInt(3), y = rs.getInt(4), z = rs.getInt(5), world = rs.getInt(6);
                        String dim = rs.getString(7), who = rs.getString(8), obj = rs.getString(9), old = rs.getString(10), extra = rs.getString(11);
                        if (who == null) continue;
                        if (action == rem || action == brk) {
                            String key = world + "," + x + "," + y + "," + z;
                            Optional<String> placer = placers.get(key);
                            if (placer == null) {
                                placer = Optional.ofNullable(ledger.placer(c, t, world, x, y, z, id));
                                placers.put(key, placer);
                            }
                            String owner = placer.orElse(null);
                            if (owner == null || owner.equalsIgnoreCase(who) || trusted(who, owner)) continue;
                            boolean theft = action == rem;
                            Bucket b = out.computeIfAbsent(new Hit(theft ? "theft" : "grief", who, owner), k -> new Bucket());
                            int n = theft ? LedgerBridge.itemCount(extra) : 1;
                            b.count += n;
                            b.items.merge(theft ? obj : old, n, Integer::sum);
                            if (b.spots.isEmpty()) { b.dim = dim; b.x = x; b.y = y; b.z = z; }
                            b.spots.add(key);
                            b.lastId = id;
                        } else if (action == kill && extra != null) {
                            Matcher m = OWNER.matcher(extra);
                            if (!m.find()) continue;
                            UUID ownerId = fromInts(m);
                            Optional<GameProfile> killer = server.getUserCache() == null ? Optional.empty() : server.getUserCache().findByName(who);
                            if (killer.isPresent() && ownerId.equals(killer.get().getId())) continue;
                            String owner = server.getUserCache() == null ? null : server.getUserCache().getByUuid(ownerId).map(GameProfile::getName).orElse(null);
                            if (owner == null) owner = "someone";
                            if (owner.equalsIgnoreCase(who) || trusted(who, owner)) continue;
                            Bucket b = out.computeIfAbsent(new Hit("pet", who, owner), k -> new Bucket());
                            b.count++;
                            Matcher nm = CUSTOM_NAME.matcher(extra);
                            String pet = (nm.find() ? nm.group(1) + " the " : "") + nice(obj);
                            b.items.merge(pet, 1, Integer::sum);
                            if (b.spots.isEmpty()) { b.dim = dim; b.x = x; b.y = y; b.z = z; }
                            b.spots.add(world + "," + x + "," + y + "," + z);
                            b.lastId = id;
                        }
                    }
                }
                if (rows < 5000) upTo = max;
            }
            lastActionId = upTo;
            return out;
        });
        for (Map.Entry<Hit, Bucket> e : found.entrySet()) raise(e.getKey(), e.getValue());
        save();
    }

    private static UUID fromInts(Matcher m) {
        long a = Integer.parseInt(m.group(1)) & 0xffffffffL, b = Integer.parseInt(m.group(2)) & 0xffffffffL;
        long c = Integer.parseInt(m.group(3)) & 0xffffffffL, d = Integer.parseInt(m.group(4)) & 0xffffffffL;
        return new UUID((a << 32) | b, (c << 32) | d);
    }

    /** Adds to a recent alert for the same people, or makes a new one (and sends a notification when it crosses the line). */
    private synchronized void raise(Hit h, Bucket b) {
        long now = System.currentTimeMillis();
        JsonObject recent = null;
        for (JsonObject a : alerts) {
            if (now - a.get("time").getAsLong() > WINDOW_MS) continue;
            if (a.get("kind").getAsString().equals(h.kind()) && a.get("who").getAsString().equalsIgnoreCase(h.who()) && a.get("victim").getAsString().equalsIgnoreCase(h.victim())) {
                recent = a;
                break;
            }
        }
        int threshold = h.kind().equals("grief") ? Math.max(1, cfg.griefBlocks) : 1;
        if (recent != null) {
            int total = recent.get("count").getAsInt() + b.count;
            recent.addProperty("count", total);
            recent.addProperty("spots", recent.get("spots").getAsInt() + b.spots.size());
            JsonObject items = recent.getAsJsonObject("items");
            b.items.forEach((k, v) -> items.addProperty(k, (items.has(k) ? items.get(k).getAsInt() : 0) + v));
            recent.addProperty("time", now);
            recent.addProperty("text", text(h, total, recent.get("spots").getAsInt(), items));
            boolean wasPending = recent.has("pending") && recent.get("pending").getAsBoolean();
            if (wasPending && total >= threshold) {
                recent.remove("pending");
                recent.addProperty("id", nextAlertId++); // now it counts as a new alert
                push(recent);
            }
            return;
        }
        JsonObject a = new JsonObject();
        a.addProperty("time", now);
        a.addProperty("kind", h.kind());
        a.addProperty("who", h.who());
        a.addProperty("victim", h.victim());
        a.addProperty("count", b.count);
        a.addProperty("spots", b.spots.size());
        JsonObject items = new JsonObject();
        b.items.forEach(items::addProperty);
        a.add("items", items);
        a.addProperty("dim", b.dim);
        a.addProperty("x", b.x);
        a.addProperty("y", b.y);
        a.addProperty("z", b.z);
        a.addProperty("text", text(h, b.count, b.spots.size(), items));
        if (b.count >= threshold) {
            a.addProperty("id", nextAlertId++);
            push(a);
        } else {
            a.addProperty("id", 0);
            a.addProperty("pending", true); // not enough yet; waits to see if more blocks get broken
        }
        alerts.addFirst(a);
        while (alerts.size() > 300) alerts.pollLast();
    }

    private static String text(Hit h, int count, int spots, JsonObject items) {
        return switch (h.kind()) {
            case "theft" -> h.who() + " took " + count + " item" + (count == 1 ? "" : "s") + " from "
                    + (spots > 1 ? spots + " of " + h.victim() + "'s chests" : h.victim() + "'s chest");
            case "grief" -> h.who() + " broke " + count + " block" + (count == 1 ? "" : "s") + " that " + h.victim() + " placed";
            default -> h.who() + " killed " + h.victim() + "'s " + (items.size() == 1 ? items.keySet().iterator().next() : count + " pets");
        };
    }

    private void push(JsonObject a) {
        String where = LedgerBridge.dimShort(a.get("dim").getAsString()) + " " + a.get("x").getAsInt() + " " + a.get("y").getAsInt() + " " + a.get("z").getAsInt();
        Notifier.send("suspicious", "Check this: " + a.get("who").getAsString(), a.get("text").getAsString() + " (near " + where + ")", "warning");
        Lore l = lore;
        if (l != null) {
            try {
                l.onCrime(a.get("kind").getAsString(), a.get("who").getAsString(), a.get("victim").getAsString(),
                        a.get("dim").getAsString(), a.get("x").getAsInt(), a.get("y").getAsInt(), a.get("z").getAsInt());
            } catch (Exception e) {
                EverwynWatch.LOG.debug("Lore crime failed", e);
            }
        }
    }

    private static String nice(String id) {
        if (id == null) return "pet";
        String p = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        return p.replace('_', ' ');
    }

    /* ---------------- sharing ---------------- */

    boolean trusted(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT), y = b.toLowerCase(Locale.ROOT);
        for (String pair : cfg.trustedPairs) {
            String[] p = pair.toLowerCase(Locale.ROOT).split("\\+");
            if (p.length == 2 && ((p[0].equals(x) && p[1].equals(y)) || (p[0].equals(y) && p[1].equals(x)))) return true;
        }
        return sameTeam(a, b);
    }

    private final Map<String, Boolean> teamCache = new HashMap<>();
    private long teamCacheAt;
    private static Method teamApi, teamManager, sameTeam;
    private static boolean noTeams;

    /** FTB Teams: players on the same team share their things. */
    private boolean sameTeam(String a, String b) {
        if (noTeams || server.getUserCache() == null) return false;
        if (System.currentTimeMillis() - teamCacheAt > 600_000) { teamCache.clear(); teamCacheAt = System.currentTimeMillis(); }
        String key = a.toLowerCase(Locale.ROOT) + "+" + b.toLowerCase(Locale.ROOT);
        Boolean known = teamCache.get(key);
        if (known != null) return known;
        boolean same = false;
        try {
            if (teamApi == null) {
                Class<?> api = Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI");
                teamApi = api.getMethod("api");
                Object inst = teamApi.invoke(null);
                teamManager = inst.getClass().getMethod("getManager");
                Object mgr = teamManager.invoke(inst);
                sameTeam = mgr.getClass().getMethod("arePlayersInSameTeam", UUID.class, UUID.class);
            }
            Optional<GameProfile> pa = server.getUserCache().findByName(a), pb = server.getUserCache().findByName(b);
            if (pa.isPresent() && pb.isPresent()) {
                Object mgr = teamManager.invoke(teamApi.invoke(null));
                same = (boolean) sameTeam.invoke(mgr, pa.get().getId(), pb.get().getId());
            }
        } catch (ClassNotFoundException e) {
            noTeams = true;
        } catch (Throwable e) {
            EverwynWatch.LOG.debug("Couldn't ask FTB Teams", e);
        }
        teamCache.put(key, same);
        return same;
    }

    /** "They share": stop alerts between these two (and drop the existing ones). */
    synchronized String trust(String a, String b) {
        if (!a.matches("[A-Za-z0-9_]{1,16}") || !b.matches("[A-Za-z0-9_]{1,16}")) throw new IllegalArgumentException("Bad player name");
        if (a.equalsIgnoreCase(b)) throw new IllegalArgumentException("Pick two different players");
        if (!trusted(a, b)) {
            cfg.trustedPairs.add(a + "+" + b);
            cfg.save();
        }
        alerts.removeIf(x -> (x.get("who").getAsString().equalsIgnoreCase(a) && x.get("victim").getAsString().equalsIgnoreCase(b))
                || (x.get("who").getAsString().equalsIgnoreCase(b) && x.get("victim").getAsString().equalsIgnoreCase(a)));
        save();
        return "No more alerts between " + a + " and " + b;
    }

    synchronized String untrust(String pair) {
        boolean removed = cfg.trustedPairs.removeIf(p -> p.equalsIgnoreCase(pair));
        if (!removed) throw new IllegalArgumentException("Not on the list");
        cfg.save();
        return "Alerts are back on for " + pair.replace("+", " and ");
    }

    synchronized String clear() {
        alerts.clear();
        save();
        return "Alerts cleared";
    }

    /* ---------------- app ---------------- */

    synchronized JsonObject json() {
        JsonObject o = new JsonObject();
        JsonArray arr = new JsonArray();
        for (JsonObject a : alerts) if (!a.has("pending")) arr.add(a);
        o.add("alerts", arr);
        o.addProperty("enabled", cfg.suspiciousAlerts);
        o.addProperty("notify", cfg.notifySuspicious);
        o.addProperty("griefBlocks", cfg.griefBlocks);
        JsonArray pairs = new JsonArray();
        cfg.trustedPairs.forEach(pairs::add);
        o.add("trusted", pairs);
        o.addProperty("ledger", ledger.status());
        o.addProperty("ledgerFixed", LedgerFix.added);
        if (problem != null) o.addProperty("problem", problem);
        return o;
    }

    synchronized long lastAlertId() {
        return nextAlertId - 1;
    }

    /* ---------------- file ---------------- */

    private synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            lastActionId = o.has("lastActionId") ? o.get("lastActionId").getAsLong() : 0;
            nextAlertId = o.has("nextAlertId") ? o.get("nextAlertId").getAsLong() : 1;
            if (o.has("alerts")) for (var e : o.getAsJsonArray("alerts")) alerts.addLast(e.getAsJsonObject());
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Couldn't read {}", file, e);
        }
    }

    private synchronized void save() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("lastActionId", lastActionId);
            o.addProperty("nextAlertId", nextAlertId);
            JsonArray arr = new JsonArray();
            for (Iterator<JsonObject> it = alerts.iterator(); it.hasNext(); ) arr.add(it.next());
            o.add("alerts", arr);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(o), StandardCharsets.UTF_8);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't save {}", file, e);
        }
    }
}
