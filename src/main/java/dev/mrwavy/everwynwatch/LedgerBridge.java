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
 * Small link to the Ledger mod's SQLite file, only used by LedgerFix to add players Ledger is missing (so Ledger can
 * save their actions). The app's Ledger screens were removed in 2.17.0.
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

    static String dimShort(String dim) {
        if (dim == null) return "";
        return switch (dim) {
            case "minecraft:overworld" -> "Overworld";
            case "minecraft:the_nether" -> "Nether";
            case "minecraft:the_end" -> "End";
            default -> dim.contains(":") ? dim.substring(dim.indexOf(':') + 1) : dim;
        };
    }
}
