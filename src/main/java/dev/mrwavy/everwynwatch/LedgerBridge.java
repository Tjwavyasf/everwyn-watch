package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.Vec3d;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/**
 * Reads the Ledger mod's log (who broke, placed, took or put what) straight from its
 * SQLite file, read-only, and runs Ledger's own rollback command for undoing griefs.
 */
final class LedgerBridge {
    private final MinecraftServer server;
    private final Path db;
    private Map<String, String> tables;

    LedgerBridge(MinecraftServer server) {
        this.server = server;
        this.db = findDatabase(server);
    }

    /** For tests: a database file directly. */
    LedgerBridge(MinecraftServer server, Path db) {
        this.server = server;
        this.db = db;
    }

    /** Ledger keeps ledger.sqlite in the world folder unless config/ledger.toml sets database location. */
    private static Path findDatabase(MinecraftServer server) {
        Path fallback = server.getSavePath(WorldSavePath.ROOT).resolve("ledger.sqlite");
        try {
            Path cfg = FabricLoader.getInstance().getConfigDir().resolve("ledger.toml");
            if (Files.exists(cfg)) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*location\\s*=\\s*[\"']([^\"']+)[\"']").matcher(Files.readString(cfg));
                if (m.find()) {
                    Path custom = Path.of(m.group(1)).resolve("ledger.sqlite");
                    if (!custom.isAbsolute()) custom = FabricLoader.getInstance().getGameDir().resolve(custom);
                    if (Files.exists(custom)) return custom;
                }
            }
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't read Ledger's config", e);
        }
        return fallback;
    }

    boolean installed() {
        return FabricLoader.getInstance().isModLoaded("ledger");
    }

    String status() {
        if (!installed()) return "missing";
        if (!Files.exists(db)) return "nodb";
        return "ready";
    }

    /**
     * Ledger keeps its database in WAL mode, which SQLite often won't open read-only, so if the read-only
     * connection fails this opens it normally (still only reading, like Ledger's own lookups do).
     */
    private long lastWarn = 0;

    /** The same database problem repeats on every scan, so the full warning goes in the log at most every 30 minutes. */
    private void warnOnce(Throwable e) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 30 * 60_000) {
            lastWarn = now;
            EverwynWatch.LOG.warn("Everwyn Watch couldn't read Ledger's database {} (this message repeats at most every 30 minutes)", db, e);
        } else {
            EverwynWatch.LOG.debug("Everwyn Watch couldn't read Ledger's database {}", db, e);
        }
    }

    private Connection connect() throws Exception {
        if (!Files.exists(db) || Files.size(db) == 0) // don't create an empty file where Ledger's database should be
            throw new IllegalArgumentException("Ledger's database isn't at " + db + " (is Ledger set up for MySQL or another folder?)");
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Ledger's database driver isn't available on this server (is Ledger set up for MySQL instead of SQLite?)");
        }
        String url = "jdbc:sqlite:" + db.toAbsolutePath();
        Properties p = new Properties();
        p.setProperty("open_mode", "1"); // read-only
        p.setProperty("busy_timeout", "5000");
        try {
            Connection c = DriverManager.getConnection(url, p);
            c.createStatement().executeQuery("SELECT 1 FROM sqlite_master LIMIT 1").close(); // make sure it really opened
            return c;
        } catch (Exception readOnlyFailed) {
            Properties q = new Properties();
            q.setProperty("busy_timeout", "5000");
            return DriverManager.getConnection(url, q);
        }
    }

    /** Table names differ in case between Ledger versions, so look them up. */
    private Map<String, String> tables(Connection c) throws Exception {
        if (tables != null) return tables;
        Map<String, String> t = new HashMap<>();
        try (ResultSet rs = c.createStatement().executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
            while (rs.next()) {
                String name = rs.getString(1);
                t.put(name.toLowerCase(Locale.ROOT).replace("_", ""), name);
            }
        }
        for (String need : new String[]{"actions", "actionidentifiers", "objectidentifiers", "worlds", "sources", "players"}) {
            if (!t.containsKey(need)) throw new IllegalStateException("Ledger database is missing table " + need);
        }
        tables = t;
        return t;
    }

    /** Recent changes in a square around (x, z). Runs on a web thread. Problems come back as a readable message. */
    JsonObject lookup(String dim, int x, int z, int radius, int hours, String player, int limit) {
        return lookup(dim, x, z, radius, hours, player, limit, 0, null);
    }

    /** before = only actions older than this id (for "Load more"); action = one Ledger action like block-break, or null for all. */
    JsonObject lookup(String dim, int x, int z, int radius, int hours, String player, int limit, long before, String action) {
        if (action != null && !action.matches("[a-z-]{1,40}")) action = null;
        if (!"ready".equals(status())) throw new IllegalArgumentException(installed() ? "Ledger hasn't made its database yet" : "Ledger isn't installed on the server");
        try {
            return query(dim, x, z, radius, hours, player, limit, before, action);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable e) { // includes driver/native-library errors, which aren't Exceptions
            tables = null; // look the tables up again next time
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            warnOnce(e);
            String why = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
            throw new IllegalArgumentException("Couldn't read Ledger's database: " + why);
        }
    }

    private JsonObject query(String dim, int x, int z, int radius, int hours, String player, int limit, long before, String action) throws Exception {
        boolean hasPlayer = player != null && !player.isBlank();
        // radius 0 with a player = everything that player did, in every world (for checking thieves and griefers)
        boolean everywhere = radius <= 0 && hasPlayer;
        radius = Math.max(1, Math.min(64, radius));
        limit = Math.max(1, Math.min(500, limit));
        long since = hours > 0 ? System.currentTimeMillis() - hours * 3_600_000L : 0;
        JsonArray rows = new JsonArray();
        Map<String, Integer> byPlayer = new HashMap<>();
        try (Connection c = connect()) {
            Map<String, String> t = tables(c);
            String sql = "SELECT a.id, ai.action_identifier, a.time, a.x, a.y, a.z, o.identifier, oo.identifier, s.name, p.player_name, a.rolled_back, w.identifier "
                    + "FROM " + t.get("actions") + " a "
                    + "JOIN " + t.get("actionidentifiers") + " ai ON ai.id = a.action_id "
                    + "JOIN " + t.get("worlds") + " w ON w.id = a.world_id "
                    + "JOIN " + t.get("objectidentifiers") + " o ON o.id = a.object_id "
                    + "JOIN " + t.get("objectidentifiers") + " oo ON oo.id = a.old_object_id "
                    + "JOIN " + t.get("sources") + " s ON s.id = a.source "
                    + "LEFT JOIN " + t.get("players") + " p ON p.id = a.player_id "
                    + (everywhere ? "WHERE 1=1" : "WHERE w.identifier = ? AND a.x BETWEEN ? AND ? AND a.z BETWEEN ? AND ?")
                    + (hasPlayer ? " AND p.player_name = ? COLLATE NOCASE" : "")
                    + (before > 0 ? " AND a.id < ?" : "")
                    + (action != null ? " AND ai.action_identifier = ?" : "")
                    + " ORDER BY a.id DESC LIMIT ?";
            try (PreparedStatement st = c.prepareStatement(sql)) {
                int i = 1;
                if (!everywhere) {
                    st.setString(i++, dim);
                    st.setInt(i++, x - radius);
                    st.setInt(i++, x + radius);
                    st.setInt(i++, z - radius);
                    st.setInt(i++, z + radius);
                }
                if (hasPlayer) st.setString(i++, player);
                if (before > 0) st.setLong(i++, before);
                if (action != null) st.setString(i++, action);
                st.setInt(i, Math.min(2000, limit * 4));
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next() && rows.size() < limit) {
                        long time = parseTime(rs.getString(3));
                        if (since > 0 && time > 0 && time < since) continue;
                        JsonObject r = new JsonObject();
                        r.addProperty("id", rs.getLong(1));
                        r.addProperty("action", rs.getString(2));
                        r.addProperty("time", time);
                        r.addProperty("x", rs.getInt(4));
                        r.addProperty("y", rs.getInt(5));
                        r.addProperty("z", rs.getInt(6));
                        r.addProperty("object", rs.getString(7));
                        r.addProperty("oldObject", rs.getString(8));
                        String who = rs.getString(10);
                        String source = rs.getString(9);
                        r.addProperty("who", who != null ? who : "@" + source);
                        r.addProperty("rolledBack", rs.getBoolean(11));
                        r.addProperty("dim", rs.getString(12));
                        rows.add(r);
                        byPlayer.merge(who != null ? who : "@" + source, 1, Integer::sum);
                    }
                }
            }
        }
        JsonObject o = new JsonObject();
        o.add("actions", rows);
        JsonObject counts = new JsonObject();
        byPlayer.forEach(counts::addProperty);
        o.add("byPlayer", counts);
        o.addProperty("everywhere", everywhere);
        return o;
    }

    /* ---------------- Ledger fix: add a missing player row ---------------- */

    /** Opens the database for writing (only used to add missing player rows). */
    private Connection connectWrite() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Properties q = new Properties();
        q.setProperty("busy_timeout", "10000");
        return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath(), q);
    }

    /** How Ledger stores ids and times in this database, read from an existing row. */
    private record Formats(String idType, int idLen, String timeType, String timeSample) {}
    private Formats formats;

    private Formats formats(Connection c) throws Exception {
        if (formats != null) return formats;
        String players = tables(c).get("players");
        String idType = "blob", timeType = "text", sample = null;
        int idLen = 16;
        try (ResultSet rs = c.createStatement().executeQuery("SELECT typeof(player_id), length(player_id), typeof(first_join), first_join FROM " + players + " LIMIT 1")) {
            if (rs.next()) {
                idType = rs.getString(1);
                idLen = rs.getInt(2);
                timeType = rs.getString(3);
                sample = rs.getString(4);
            }
        }
        if (sample == null) { // no players yet: look at an action's time instead
            try (ResultSet rs = c.createStatement().executeQuery("SELECT typeof(time), time FROM " + tables(c).get("actions") + " LIMIT 1")) {
                if (rs.next()) {
                    timeType = rs.getString(1);
                    sample = rs.getString(2);
                }
            }
        }
        return formats = new Formats(idType, idLen, timeType, sample);
    }

    private static Object idValue(Formats f, UUID id) {
        if ("text".equals(f.idType())) return f.idLen() == 32 ? id.toString().replace("-", "") : id.toString();
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(16);
        bb.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        return bb.array();
    }

    /** A time value written the same way Ledger writes its times (so comparisons and Ledger's own reading work). */
    static Object timeValue(String type, String sample, Instant when) {
        if ("integer".equals(type)) {
            long n = sample == null ? 0 : parseLongOr(sample);
            return n > 100_000_000_000L || n == 0 ? when.toEpochMilli() : when.getEpochSecond();
        }
        if ("real".equals(type)) return when.toEpochMilli() / 1000.0;
        java.time.LocalDateTime t = java.time.LocalDateTime.ofInstant(when, ZoneOffset.UTC);
        String date = String.format(Locale.ROOT, "%04d-%02d-%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth());
        String clock = String.format(Locale.ROOT, "%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond());
        char sep = ' ';
        int digits = 3;
        String suffix = "";
        if (sample != null && sample.length() >= 19) {
            sep = sample.charAt(10);
            int i = 19;
            digits = 0;
            if (sample.length() > 19 && sample.charAt(19) == '.') {
                i = 20;
                while (i < sample.length() && Character.isDigit(sample.charAt(i))) { i++; digits++; }
            }
            suffix = sample.substring(i);
        }
        String frac = "";
        if (digits > 0) {
            String nanos = String.format(Locale.ROOT, "%09d", t.getNano());
            frac = "." + (digits <= 9 ? nanos.substring(0, digits) : nanos + "0".repeat(digits - 9));
        }
        return date + sep + clock + frac + suffix;
    }

    private static long parseLongOr(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    /** Adds a player Ledger doesn't know yet. True if a row was added. Background thread. */
    synchronized boolean ensurePlayer(UUID id, String name) throws Exception {
        if (!"ready".equals(status())) return false;
        String clean = name == null ? "" : name.replaceAll("[^A-Za-z0-9_\\[\\]().-]", "");
        if (clean.isBlank()) clean = "?" + id.toString().substring(0, 8);
        if (clean.length() > 16) clean = clean.substring(0, 16);
        try (Connection c = connectWrite()) {
            String players = tables(c).get("players");
            Formats f = formats(c);
            Object idv = idValue(f, id);
            try (PreparedStatement st = c.prepareStatement("SELECT 1 FROM " + players + " WHERE player_id = ?")) {
                st.setObject(1, idv);
                try (ResultSet rs = st.executeQuery()) {
                    if (rs.next()) return false;
                }
            }
            Object now = timeValue(f.timeType(), f.timeSample(), Instant.now());
            try (PreparedStatement st = c.prepareStatement("INSERT OR IGNORE INTO " + players + " (player_id, player_name, first_join, last_join) VALUES (?, ?, ?, ?)")) {
                st.setObject(1, idv);
                st.setString(2, clean);
                st.setObject(3, now);
                st.setObject(4, now);
                return st.executeUpdate() > 0;
            }
        }
    }

    /* ---------------- shared helpers for the checks below ---------------- */

    /** Runs a read on the Ledger database, turning any problem into a readable message. */
    interface Read<T> { T run(Connection c, Map<String, String> t) throws Exception; }

    <T> T read(Read<T> body) {
        if (!"ready".equals(status())) throw new IllegalArgumentException(installed() ? "Ledger hasn't made its database yet" : "Ledger isn't installed on the server");
        try (Connection c = connect()) {
            return body.run(c, tables(c));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable e) {
            tables = null;
            formats = null;
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            warnOnce(e);
            throw new IllegalArgumentException("Couldn't read Ledger's database: " + (root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage()));
        }
    }

    private final Map<String, Integer> actionIds = new java.util.concurrent.ConcurrentHashMap<>();

    /** Ledger's number for an action like "block-place", or -1 if it has never happened. */
    int actionId(Connection c, Map<String, String> t, String name) throws Exception {
        Integer known = actionIds.get(name);
        if (known != null) return known;
        try (PreparedStatement st = c.prepareStatement("SELECT id FROM " + t.get("actionidentifiers") + " WHERE action_identifier = ?")) {
            st.setString(1, name);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) return -1;
                int id = rs.getInt(1);
                actionIds.put(name, id);
                return id;
            }
        }
    }

    /** The time value for "this long ago", in the database's own format. */
    Object since(Connection c, long millisAgo) throws Exception {
        Formats f = formats(c);
        return timeValue(f.timeType(), f.timeSample(), Instant.now().minusMillis(millisAgo));
    }

    /** Who placed the block at this spot most recently (before action id `before`, 0 = any), or null. */
    String placer(Connection c, Map<String, String> t, int worldId, int x, int y, int z, long before) throws Exception {
        int place = actionId(c, t, "block-place");
        if (place < 0) return null;
        try (PreparedStatement st = c.prepareStatement("SELECT p.player_name FROM " + t.get("actions") + " a JOIN " + t.get("players") + " p ON p.id = a.player_id "
                + "WHERE a.x = ? AND a.y = ? AND a.z = ? AND a.world_id = ? AND a.action_id = ?" + (before > 0 ? " AND a.id < ?" : "") + " ORDER BY a.id DESC LIMIT 1")) {
            st.setInt(1, x); st.setInt(2, y); st.setInt(3, z); st.setInt(4, worldId); st.setInt(5, place);
            if (before > 0) st.setLong(6, before);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Item count from Ledger's saved item ("Count:5b" on 1.20.1, "count:5" on newer). */
    static int itemCount(String extra) {
        if (extra == null) return 1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[Cc]ount\\s*:\\s*(\\d+)").matcher(extra);
        return m.find() ? Math.max(1, Integer.parseInt(m.group(1))) : 1;
    }

    static long time(String s) { return parseTime(s); }

    static String dimShort(String dim) {
        if (dim == null) return "";
        return switch (dim) {
            case "minecraft:overworld" -> "Overworld";
            case "minecraft:the_nether" -> "Nether";
            case "minecraft:the_end" -> "End";
            default -> dim.contains(":") ? dim.substring(dim.indexOf(':') + 1) : dim;
        };
    }

    /* ---------------- X-ray check ---------------- */

    private static final Set<String> STONE = Set.of("minecraft:stone", "minecraft:deepslate", "minecraft:tuff", "minecraft:granite", "minecraft:diorite", "minecraft:andesite");
    private static final Set<String> NETHER = Set.of("minecraft:netherrack", "minecraft:basalt", "minecraft:blackstone");
    private JsonObject xrayCache;
    private long xrayAt;
    private int xrayDays;

    /** Ore mined compared to stone mined, per player, over the last `days` days. Web thread; cached 5 minutes. */
    synchronized JsonObject xray(int days) {
        days = Math.max(1, Math.min(365, days));
        if (xrayCache != null && xrayDays == days && System.currentTimeMillis() - xrayAt < 300_000) return xrayCache;
        final int d = days;
        JsonObject out = read((c, t) -> {
            int brk = actionId(c, t, "block-break");
            Map<String, long[]> per = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER); // stone, diamond, nether, debris, otherOres
            if (brk >= 0) {
                String sql = "SELECT p.player_name, oo.identifier, COUNT(*) FROM " + t.get("actions") + " a "
                        + "JOIN " + t.get("players") + " p ON p.id = a.player_id "
                        + "JOIN " + t.get("objectidentifiers") + " oo ON oo.id = a.old_object_id "
                        + "WHERE a.action_id = ? AND a.time >= ? AND (oo.identifier IN ('" + String.join("','", STONE) + "','" + String.join("','", NETHER) + "') "
                        + "OR oo.identifier LIKE '%\\_ore' ESCAPE '\\' OR oo.identifier LIKE '%ancient\\_debris' ESCAPE '\\') "
                        + "GROUP BY p.player_name, oo.identifier";
                try (PreparedStatement st = c.prepareStatement(sql)) {
                    st.setInt(1, brk);
                    st.setObject(2, since(c, d * 86_400_000L));
                    try (ResultSet rs = st.executeQuery()) {
                        while (rs.next()) {
                            String who = rs.getString(1), id = rs.getString(2);
                            long n = rs.getLong(3);
                            if (who == null || id == null) continue;
                            long[] v = per.computeIfAbsent(who, k -> new long[5]);
                            if (STONE.contains(id)) v[0] += n;
                            else if (NETHER.contains(id)) v[2] += n;
                            else if (id.endsWith("diamond_ore")) v[1] += n;
                            else if (id.endsWith("ancient_debris")) v[3] += n;
                            else v[4] += n;
                        }
                    }
                }
            }
            long ts = 0, td = 0, tn = 0, tdb = 0;
            for (long[] v : per.values()) { ts += v[0]; td += v[1]; tn += v[2]; tdb += v[3]; }
            double avgD = ts > 0 ? td * 1000.0 / ts : 0, avgDb = tn > 0 ? tdb * 1000.0 / tn : 0;
            JsonArray players = new JsonArray();
            for (Map.Entry<String, long[]> e : per.entrySet()) {
                long[] v = e.getValue();
                double rd = v[0] > 0 ? v[1] * 1000.0 / v[0] : 0, rdb = v[2] > 0 ? v[3] * 1000.0 / v[2] : 0;
                int level = 0; // 0 normal, 1 worth a look, 2 very likely
                if (v[0] >= 300 && v[1] >= 8 && avgD > 0) level = Math.max(level, rd >= avgD * 4 ? 2 : rd >= avgD * 2 ? 1 : 0);
                if (v[2] >= 300 && v[3] >= 6 && avgDb > 0) level = Math.max(level, rdb >= avgDb * 4 ? 2 : rdb >= avgDb * 2 ? 1 : 0);
                // very few stone blocks for a lot of diamonds is the classic tunnel-straight-to-ore sign
                if (v[1] >= 10 && v[0] < v[1] * 40) level = Math.max(level, 2);
                if (v[3] >= 8 && v[2] < v[3] * 40) level = Math.max(level, 2);
                JsonObject o = new JsonObject();
                o.addProperty("name", e.getKey());
                o.addProperty("stone", v[0]);
                o.addProperty("diamonds", v[1]);
                o.addProperty("nether", v[2]);
                o.addProperty("debris", v[3]);
                o.addProperty("otherOres", v[4]);
                o.addProperty("diamondRate", Math.round(rd * 10) / 10.0);
                o.addProperty("debrisRate", Math.round(rdb * 10) / 10.0);
                o.addProperty("level", level);
                players.add(o);
            }
            JsonObject r = new JsonObject();
            r.add("players", players);
            r.addProperty("avgDiamondRate", Math.round(avgD * 10) / 10.0);
            r.addProperty("avgDebrisRate", Math.round(avgDb * 10) / 10.0);
            r.addProperty("days", d);
            return r;
        });
        xrayCache = out;
        xrayAt = System.currentTimeMillis();
        xrayDays = days;
        return out;
    }

    /* ---------------- chest history ---------------- */

    private int worldId(Connection c, Map<String, String> t, String dim) throws Exception {
        try (PreparedStatement st = c.prepareStatement("SELECT id FROM " + t.get("worlds") + " WHERE identifier = ?")) {
            st.setString(1, dim);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Ledger hasn't recorded anything in " + dim + " yet");
                return rs.getInt(1);
            }
        }
    }

    /** Containers with items taken or put in near (x, z), with who placed each and who used it. Web thread. */
    JsonObject containers(String dim, int x, int z, int radius) {
        int r = Math.max(1, Math.min(48, radius));
        return read((c, t) -> {
            int w = worldId(c, t, dim);
            int ins = actionId(c, t, "item-insert"), rem = actionId(c, t, "item-remove");
            Map<String, JsonObject> spots = new java.util.LinkedHashMap<>();
            Map<String, Map<String, int[]>> people = new HashMap<>();
            if (ins >= 0 || rem >= 0) {
                String sql = "SELECT a.x, a.y, a.z, a.action_id, p.player_name, COUNT(*), MAX(a.id), MAX(a.time) FROM " + t.get("actions") + " a "
                        + "LEFT JOIN " + t.get("players") + " p ON p.id = a.player_id "
                        + "WHERE a.world_id = ? AND a.x BETWEEN ? AND ? AND a.z BETWEEN ? AND ? AND a.action_id IN (?, ?) "
                        + "GROUP BY a.x, a.y, a.z, a.action_id, p.player_name ORDER BY MAX(a.id) DESC LIMIT 600";
                try (PreparedStatement st = c.prepareStatement(sql)) {
                    st.setInt(1, w); st.setInt(2, x - r); st.setInt(3, x + r); st.setInt(4, z - r); st.setInt(5, z + r);
                    st.setInt(6, ins); st.setInt(7, rem);
                    try (ResultSet rs = st.executeQuery()) {
                        while (rs.next()) {
                            String key = rs.getInt(1) + "," + rs.getInt(2) + "," + rs.getInt(3);
                            JsonObject o = spots.get(key);
                            if (o == null) {
                                if (spots.size() >= 60) continue;
                                o = new JsonObject();
                                o.addProperty("x", rs.getInt(1)); o.addProperty("y", rs.getInt(2)); o.addProperty("z", rs.getInt(3));
                                o.addProperty("last", parseTime(rs.getString(8)));
                                spots.put(key, o);
                            }
                            String who = rs.getString(5) == null ? "(no player)" : rs.getString(5);
                            int[] tp = people.computeIfAbsent(key, k -> new java.util.LinkedHashMap<>()).computeIfAbsent(who, k -> new int[2]);
                            if (rs.getInt(4) == rem) tp[0] += rs.getInt(6); else tp[1] += rs.getInt(6);
                        }
                    }
                }
            }
            JsonArray arr = new JsonArray();
            int place = actionId(c, t, "block-place");
            for (Map.Entry<String, JsonObject> e : spots.entrySet()) {
                JsonObject o = e.getValue();
                int cx = o.get("x").getAsInt(), cy = o.get("y").getAsInt(), cz = o.get("z").getAsInt();
                if (place >= 0) {
                    try (PreparedStatement st = c.prepareStatement("SELECT p.player_name, o.identifier, a.time FROM " + t.get("actions") + " a "
                            + "LEFT JOIN " + t.get("players") + " p ON p.id = a.player_id JOIN " + t.get("objectidentifiers") + " o ON o.id = a.object_id "
                            + "WHERE a.x = ? AND a.y = ? AND a.z = ? AND a.world_id = ? AND a.action_id = ? ORDER BY a.id DESC LIMIT 1")) {
                        st.setInt(1, cx); st.setInt(2, cy); st.setInt(3, cz); st.setInt(4, w); st.setInt(5, place);
                        try (ResultSet rs = st.executeQuery()) {
                            if (rs.next()) {
                                o.addProperty("placedBy", rs.getString(1));
                                o.addProperty("block", rs.getString(2));
                                o.addProperty("placedTime", parseTime(rs.getString(3)));
                            }
                        }
                    }
                }
                JsonArray ppl = new JsonArray();
                people.getOrDefault(e.getKey(), Map.of()).forEach((who, tp) -> {
                    JsonObject p = new JsonObject();
                    p.addProperty("name", who);
                    p.addProperty("took", tp[0]);
                    p.addProperty("put", tp[1]);
                    ppl.add(p);
                });
                o.add("people", ppl);
                arr.add(o);
            }
            JsonObject out = new JsonObject();
            out.add("containers", arr);
            return out;
        });
    }

    /** Everything taken from or put into one container, newest first (before = id for Load more). Web thread. */
    JsonObject chest(String dim, int x, int y, int z, long before) {
        return read((c, t) -> {
            int w = worldId(c, t, dim);
            int ins = actionId(c, t, "item-insert"), rem = actionId(c, t, "item-remove");
            JsonArray rows = new JsonArray();
            String sql = "SELECT a.id, a.action_id, a.time, o.identifier, a.extra_data, p.player_name, s.name, a.rolled_back FROM " + t.get("actions") + " a "
                    + "JOIN " + t.get("objectidentifiers") + " o ON o.id = a.object_id JOIN " + t.get("sources") + " s ON s.id = a.source "
                    + "LEFT JOIN " + t.get("players") + " p ON p.id = a.player_id "
                    + "WHERE a.x = ? AND a.y = ? AND a.z = ? AND a.world_id = ? AND a.action_id IN (?, ?)" + (before > 0 ? " AND a.id < ?" : "") + " ORDER BY a.id DESC LIMIT 200";
            try (PreparedStatement st = c.prepareStatement(sql)) {
                st.setInt(1, x); st.setInt(2, y); st.setInt(3, z); st.setInt(4, w); st.setInt(5, ins); st.setInt(6, rem);
                if (before > 0) st.setLong(7, before);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        JsonObject r = new JsonObject();
                        r.addProperty("id", rs.getLong(1));
                        r.addProperty("took", rs.getInt(2) == rem);
                        r.addProperty("time", parseTime(rs.getString(3)));
                        r.addProperty("item", rs.getString(4));
                        r.addProperty("count", itemCount(rs.getString(5)));
                        String who = rs.getString(6);
                        r.addProperty("who", who != null ? who : "@" + rs.getString(7));
                        r.addProperty("rolledBack", rs.getBoolean(8));
                        rows.add(r);
                    }
                }
            }
            JsonObject out = new JsonObject();
            out.add("actions", rows);
            out.addProperty("more", rows.size() >= 200);
            int place = actionId(c, t, "block-place");
            if (place >= 0) {
                try (PreparedStatement st = c.prepareStatement("SELECT p.player_name, o.identifier, a.time FROM " + t.get("actions") + " a "
                        + "LEFT JOIN " + t.get("players") + " p ON p.id = a.player_id JOIN " + t.get("objectidentifiers") + " o ON o.id = a.object_id "
                        + "WHERE a.x = ? AND a.y = ? AND a.z = ? AND a.world_id = ? AND a.action_id = ? ORDER BY a.id DESC LIMIT 1")) {
                    st.setInt(1, x); st.setInt(2, y); st.setInt(3, z); st.setInt(4, w); st.setInt(5, place);
                    try (ResultSet rs = st.executeQuery()) {
                        if (rs.next()) {
                            out.addProperty("placedBy", rs.getString(1));
                            out.addProperty("block", rs.getString(2));
                            out.addProperty("placedTime", parseTime(rs.getString(3)));
                        }
                    }
                }
            }
            return out;
        });
    }

    /** Undo changes around a spot using Ledger's rollback. Server thread. */
    String rollback(String dim, int x, int y, int z, int radius, int hours, String player) {
        if (!"ready".equals(status())) throw new IllegalArgumentException("Ledger isn't available");
        ServerWorld world = null;
        for (ServerWorld w : server.getWorlds()) {
            if (w.getRegistryKey().getValue().toString().equals(dim)) world = w;
        }
        if (world == null) throw new IllegalArgumentException("Unknown dimension");
        radius = Math.max(2, Math.min(64, radius));
        hours = Math.max(1, Math.min(24 * 30, hours));
        StringBuilder cmd = new StringBuilder("ledger rollback range:").append(radius).append(" after:").append(hours).append("h");
        if (player != null && !player.isBlank()) {
            if (!player.matches("@?[A-Za-z0-9_]{1,30}")) throw new IllegalArgumentException("Bad player name");
            cmd.append(" source:").append(player);
        }
        ServerCommandSource src = server.getCommandSource().withWorld(world).withPosition(new Vec3d(x + 0.5, y + 0.5, z + 0.5));
        server.getCommandManager().executeWithPrefix(src, cmd.toString());
        return "Rolling back changes within " + radius + " blocks from the last " + hours + "h"
                + (player != null && !player.isBlank() ? " by " + player : "") + ". Ledger works in the background; give it a few seconds.";
    }

    private static long parseTime(String s) {
        if (s == null) return 0;
        try {
            long n = Long.parseLong(s.trim());
            return n > 100_000_000_000L ? n : n * 1000;
        } catch (NumberFormatException ignored) {
            // text timestamp
        }
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception ignored) {
            // no zone
        }
        try {
            String t = s.trim().replace(' ', 'T');
            if (t.length() > 26) t = t.substring(0, 26);
            return LocalDateTime.parse(t).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }
}
