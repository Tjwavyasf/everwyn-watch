package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

/** Settings saved to config/everwyn-watch.json. */
public class WatchConfig {
    /** Port the dashboard listens on. Your host must allow this port. */
    public int port = 8125;
    /** Leave as 0.0.0.0 so you can reach it from your phone. */
    public String bindAddress = "0.0.0.0";
    /** Password for the dashboard. Generated on first start. Change it any time. */
    public String token = "";
    /** Shown at the top of the app. */
    public String serverName = "Everwyn SMP";
    /** Your name in game when you message or broadcast from the app, and your name in the app. */
    public String adminName = "Everwyn God";
    /** How often (in ticks, 20 = 1 second) player data is refreshed. */
    public int snapshotIntervalTicks = 20;
    /** Show player inventories in the app. */
    public boolean showInventory = true;
    /** Allow kick / message / teleport / heal / gamemode from the app. */
    public boolean allowAdminActions = true;
    /** How many chat/feed lines to keep in memory. */
    public int eventBufferSize = 500;
    /** How long a rendered map tile is reused before it is redrawn. */
    public int tileCacheSeconds = 120;
    /** Limit on new map tiles drawn per second, to protect TPS. */
    public int maxTileRendersPerSecond = 6;
    /**
     * How shared waypoints name the dimension for Xaero's Minimap. false = "Internal-overworld-waypoints"
     * (what most 1.20.1 Xaero versions expect). If players' [Add] button does nothing, flip this in the app.
     */
    public boolean xaeroUseUnderscores = false;

    /** Push notifications through the free ntfy app. Subscribe to this topic in the app. */
    public boolean notificationsEnabled = true;
    public String ntfyServer = "https://ntfy.sh";
    public String ntfyTopic = "";
    public boolean notifyJoin = true;
    public boolean notifyFirstJoin = true;
    public boolean notifyLeave = false;
    public boolean notifyDeath = false;
    public boolean notifyChallenge = true;
    /** Optional: your dashboard address, so tapping a notification opens it. */
    public String dashboardUrl = "";

    /** How many deaths to keep in the death vault (all players combined). */
    public int deathHistoryLimit = 300;
    /** If a death leaves no grave and no dropped items (void, lava, broken grave), give the items back when they respawn. */
    public boolean blessLostDeaths = true;

    /** Server health alerts */
    public boolean notifyLag = true;
    public boolean notifyServer = true;
    /** Phone alert when someone takes from another player's chest, breaks their blocks or kills their pet. */
    public boolean notifySuspicious = true;
    public double lagTpsThreshold = 15.0;

    /** Automated hostile population protection. Loaded mobs only, every 10 seconds. */
    public boolean mobGuardEnabled = true;
    public int mobGuardPerChunk = 16;
    public int mobGuardPerDimension = 200;
    /** Mobs near players are never removed. */
    public int mobGuardPlayerDistance = 48;
    /** Maximum removals in any 10-second scan. */
    public int mobGuardMaxRemovedPerScan = 25;
    /** If TPS remains below this for a minute, tighten limits temporarily. */
    public double mobGuardEmergencyTps = 14.0;

    /** Players can type "mob wave go" in chat to start a random mob wave challenge around them. */
    public boolean chatMobWaves = true;
    /** Minutes a player waits between random mob waves. */
    public int chatMobWaveCooldownMin = 10;

    /** Key the Everwyn Crash Reporter mod (in players' modpacks) uses to send crash reports. Not the app password. */
    public String crashKey = "";
    /** Push notification / Discord message when someone's game crashes. */
    public boolean notifyCrash = true;

    /** Danger: only enable if your host is CONFIRMED to restart a cleanly stopped server. */
    public boolean hostRestartsOnStop = false;

    /** Leaderboard page anyone can open at http://your-ip:port/board (off by default). */
    public boolean publicLeaderboard = false;

    /** Discord channel webhook (Channel settings, Integrations, Webhooks, Copy URL). Leave empty to turn off. */
    public String discordWebhook = "";
    public boolean discordChat = true;
    public boolean discordJoins = true;
    public boolean discordDeaths = true;
    public boolean discordEvents = true;
    public boolean discordServer = true;

    /** Watch Ledger for theft, griefing and pet killing (needs the Ledger mod). */
    public boolean suspiciousAlerts = true;
    /** How many of another player's blocks someone must break (within 15 minutes) before it counts as griefing. */
    public int griefBlocks = 8;
    /** Pairs of players who share their things ("Name1+Name2"); no alerts between them. Same FTB team counts too. */
    public java.util.List<String> trustedPairs = new java.util.ArrayList<>();

    /** Minecraft names of staff whose creative/spectator and teleport commands are limited per day. */
    public java.util.List<String> limitedStaff = new java.util.ArrayList<>();
    /** Times a day limited staff (and moderator logins in the app) may go into creative or spectator. */
    public int staffCreativePerDay = 2;
    /** Times a day limited staff (and moderator logins in the app) may teleport. */
    public int staffTeleportPerDay = 2;
    /** How long each creative use lasts (minutes). After that, or when the uses run out, they're put back in survival. */
    public int staffCreativeMinutes = 30;

    /** The lore keeper: feuds between the peoples, Border Wars, rivals and the Heart of Everwyn, written into the Chronicle. */
    public boolean loreEnabled = true;
    /** Announce Chronicle news in game chat (and Discord, if events are on there). */
    public boolean loreBroadcast = true;

    /** Extra logins for helpers. Roles: admin, helper, viewer. Managed from the app. */
    public java.util.List<AccountEntry> accounts = new java.util.ArrayList<>();

    public static class AccountEntry {
        public String name;
        public String token;
        /** The one device (phone/browser) this login works on; empty until first use. The owner can reset it in the app. */
        public String device;
        public long deviceSince;
        public long blockedTries;
        public long lastBlocked;
        public String lastBlockedIp;
        public String role;
        public long created;
        /** Moderators only: the app actions the owner allowed this login. Missing = the standard moderator set. */
        public java.util.List<String> allow;
        /** Moderators only: their Minecraft name, so their ticked actions also limit their commands in game. Missing = the login name. */
        public String mc;
    }

    private transient Path path;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static WatchConfig load(Path path) {
        WatchConfig cfg = null;
        if (Files.exists(path)) {
            try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                cfg = GSON.fromJson(r, WatchConfig.class);
            } catch (Exception e) {
                // Never write defaults over a file we could not read: keep a copy so the owner's port and passwords are not lost.
                Path broken = path.resolveSibling(path.getFileName() + ".broken-" + System.currentTimeMillis());
                try {
                    Files.copy(path, broken);
                    EverwynWatch.LOG.error("Could not read {} (a typo in the file?). Your old settings were copied to {}. Fix that file and rename it back. Using defaults for now.", path, broken.getFileName(), e);
                } catch (IOException copyFail) {
                    EverwynWatch.LOG.error("Could not read {} and could not back it up, leaving it untouched. Using defaults for now.", path, e);
                    cfg = new WatchConfig();
                    cfg.token = randomToken();
                    cfg.crashKey = newCrashKey();
                    cfg.ntfyTopic = "everwyn-" + randomToken().substring(0, 16).toLowerCase();
                    cfg.path = null;
                    return cfg;
                }
            }
        }
        if (cfg == null) cfg = new WatchConfig();
        if (cfg.token == null || cfg.token.isBlank()) cfg.token = randomToken();
        if (cfg.crashKey == null || cfg.crashKey.isBlank()) cfg.crashKey = newCrashKey();
        if (cfg.ntfyTopic == null || cfg.ntfyTopic.isBlank()) cfg.ntfyTopic = "everwyn-" + randomToken().substring(0, 16).toLowerCase();
        cfg.path = path;
        cfg.save(path);
        return cfg;
    }

    public void save() {
        if (path != null) save(path);
    }

    public void save(Path path) {
        try {
            Files.createDirectories(path.getParent());
            try (Writer w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(this, w);
            }
        } catch (IOException e) {
            EverwynWatch.LOG.error("Could not save {}", path, e);
        }
    }

    static String newCrashKey() {
        return "crash-" + randomToken().substring(0, 20).toLowerCase();
    }

    private static String randomToken() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 24; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
        return sb.toString();
    }
}
