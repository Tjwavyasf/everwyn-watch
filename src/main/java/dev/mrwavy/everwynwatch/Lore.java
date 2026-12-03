package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.entity.LivingEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The server's lore keeper. It watches what players do (PvP kills, theft, griefing, pet killing, boss kills)
 * and turns it into a living story: feuds between the four peoples rise and fall, a feud that boils over
 * becomes a timed Border War with a score, players who keep killing each other become rivals, and the
 * Heart of Everwyn weakens with bloodshed and recovers with heroism and peace. Everything is written into
 * the Chronicle (app Lore tab) and announced in chat (and Discord, if events are on).
 * State: config/everwyn-watch-lore.json.
 */
final class Lore {
    /** The four peoples from everwynsmp.online. */
    enum People {
        VALEDORN("Valedorn", "the Iron Crown"), AELORIA("Aeloria", "the old courts"),
        BRIDGEBORN("the Bridgeborn", "the border villages"), UNDERKIN("the Underkin", "the halls under the hills");
        final String display, seat;
        People(String display, String seat) { this.display = display; this.seat = seat; }
        String plain() { return display.replace("the ", ""); }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final double WAR_AT = 90, HOSTILE_AT = 60, TENSE_AT = 30;
    private static final long WAR_MS = 60 * 60_000L, WAR_COOLDOWN_MS = 24 * 3_600_000L;
    private static final int[] HEART_BANDS = {80, 60, 40, 20, 5};
    private static final Set<String> BOSSES = Set.of("minecraft:ender_dragon", "minecraft:wither", "minecraft:warden", "minecraft:elder_guardian");

    private final MinecraftServer server;
    private final WatchConfig cfg;
    private final EventLog events;
    private final Path file;
    private final Random rnd = new Random();
    private ScheduledExecutorService exec;

    // saved state
    private double heart = 60;
    private int heartBand = -1;
    private final Map<String, Double> feuds = new LinkedHashMap<>();
    private final Map<String, Long> warCooldown = new LinkedHashMap<>();
    private JsonObject war; // a, b, start, end, scoreA, scoreB
    private final Map<String, JsonObject> rivals = new LinkedHashMap<>(); // "a|b" (lowercase, sorted) -> {a, b, ka, kb, last}
    private final Map<String, String> peopleOf = new LinkedHashMap<>(); // player name -> People name
    private final Deque<JsonObject> chronicle = new ArrayDeque<>();
    private long lastPvp, lastBroadcast, lastPeace;

    Lore(MinecraftServer server, WatchConfig cfg, EventLog events, Path file) {
        this.server = server;
        this.cfg = cfg;
        this.events = events;
        this.file = file;
        load();
        if (heartBand < 0) heartBand = band(heart);
        if (lastPeace == 0) lastPeace = System.currentTimeMillis();
    }

    void start() {
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Everwyn lore");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(() -> {
            try {
                server.execute(this::learnOrigins);
                tick();
            } catch (Throwable e) {
                EverwynWatch.LOG.debug("Lore tick failed", e);
            }
        }, 60, 60, TimeUnit.SECONDS);
    }

    void stop() {
        if (exec != null) exec.shutdownNow();
        save();
    }

    /* ---------------- peoples ---------------- */

    static People peopleFromOrigin(String origin) {
        if (origin == null) return null;
        String o = origin.toLowerCase(Locale.ROOT);
        if (o.contains("half")) return People.BRIDGEBORN;
        if (o.contains("goblin")) return People.UNDERKIN;
        if (o.contains("elf") || o.contains("elv")) return People.AELORIA;
        if (o.contains("human")) return People.VALEDORN;
        return null;
    }

    /** Server thread: remember each online player's people (Origins only works while they're online). */
    void learnOrigins() {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) people(p);
    }

    private People people(ServerPlayerEntity p) {
        String name = p.getGameProfile().getName();
        People found = peopleFromOrigin(OriginsCompat.origin(p));
        if (found != null) {
            String before;
            synchronized (this) {
                before = peopleOf.put(name, found.name());
            }
            if (before == null && cfg.loreEnabled) {
                write("arrival", "A new soul of " + found.plain(), pick(
                        "%s was born among %s. The Chronicle opens a new page.",
                        "%s has joined %s. Old allies take note, and so do old enemies.",
                        "The bloodline of %2$s grows: %1$s has arrived."), name, found.display);
            }
            return found;
        }
        synchronized (this) {
            String known = peopleOf.get(name);
            return known == null ? null : People.valueOf(known);
        }
    }

    private synchronized People peopleOf(String name) {
        String known = peopleOf.get(name);
        if (known != null) return People.valueOf(known);
        for (Map.Entry<String, String> e : peopleOf.entrySet()) if (e.getKey().equalsIgnoreCase(name)) return People.valueOf(e.getValue());
        return null;
    }

    private static String key(People a, People b) {
        return a.ordinal() < b.ordinal() ? a.name() + "|" + b.name() : b.name() + "|" + a.name();
    }

    private static String who(String name, People p) {
        return p == null ? name : name + " of " + p.plain();
    }

    /* ---------------- what happens in the world ---------------- */

    /** Server thread: a player killed another player. */
    void onPlayerKill(ServerPlayerEntity killer, ServerPlayerEntity victim) {
        if (!cfg.loreEnabled) return;
        People pk = people(killer), pv = people(victim);
        String k = killer.getGameProfile().getName(), v = victim.getGameProfile().getName();
        String where = place(victim);
        synchronized (this) {
            lastPvp = System.currentTimeMillis();
            heart(-1);
            rivalry(k, v);
            if (pk != null && pv != null && pk != pv) {
                if (war != null && warBetween(pk, pv)) {
                    boolean aWon = war.get("a").getAsString().equals(pk.name());
                    String f = aWon ? "scoreA" : "scoreB";
                    war.addProperty(f, war.get(f).getAsInt() + 1);
                    write("war", "Blood on the border", "%s struck down %s %s. The war stands %s.", who(k, pk), who(v, pv), where, warScore());
                } else {
                    raise(pk, pv, 12);
                    write("pvp", "Steel between peoples", pick(
                            "%s slew %s %s. In %s, the tale is already being told.",
                            "%s cut down %s %s. %s will not forget this.",
                            "%s fell to %s's blade %s. Word travels fast through %s."),
                            pk == null ? k : who(k, pk), who(v, pv), where, pv.seat);
                }
            } else if (pk != null && pk == pv) {
                heart(-1);
                write("pvp", "Kinslaying", pick(
                        "%s killed their own kin, %s, %s. %s is shaken.",
                        "Blood within %4$s: %1$s slew %2$s %3$s."), k, v, where, pk.display);
            } else {
                write("pvp", "A life taken", "%s killed %s %s.", who(k, pk), who(v, pv), where);
            }
        }
        save();
    }

    /** Server thread: someone killed a boss-sized creature. */
    void onBossKill(ServerPlayerEntity killer, LivingEntity boss) {
        if (!cfg.loreEnabled) return;
        People pk = people(killer);
        String name = boss.getDisplayName().getString();
        synchronized (this) {
            heart(BOSSES.contains(Registries.ENTITY_TYPE.getId(boss.getType()).toString()) ? 5 : 3);
            write("hero", "A great beast falls", pick(
                    "%s has slain %s %s. The Heart of Everwyn stirs at the news.",
                    "Songs will be sung of %s, who brought down %s %s.",
                    "%s defeated %s %s. Even rival crowns raise a cup tonight."), who(killer.getGameProfile().getName(), pk), name, place(killer));
            if (pk != null) for (People other : People.values()) if (other != pk) calm(pk, other, 4);
        }
        save();
    }

    static boolean isBoss(LivingEntity e) {
        String id = Registries.ENTITY_TYPE.getId(e.getType()).toString();
        if (BOSSES.contains(id)) return true;
        return e.getMaxHealth() >= 150 || id.contains("boss");
    }

    /** From the suspicious activity watcher: theft, grief or pet killing between players. Any thread. */
    void onCrime(String kind, String thief, String victim, String dim, int x, int y, int z) {
        if (!cfg.loreEnabled) return;
        People pt = peopleOf(thief), pv = peopleOf(victim);
        String where = "near " + x + ", " + z + (dim != null && !dim.endsWith("overworld") ? " (" + LedgerBridge.dimShort(dim) + ")" : "");
        synchronized (this) {
            heart(-0.5);
            if (pt != null && pv != null && pt != pv) {
                raise(pt, pv, kind.equals("theft") ? 6 : kind.equals("grief") ? 8 : 10);
                switch (kind) {
                    case "theft" -> write("crime", "Thieves in the night", pick(
                            "%s was seen leaving %s's stores %s. %s calls it theft; others call it tribute.",
                            "Goods vanished from %2$s's chests %3$s, and the trail leads to %1$s. %4$s demands answers."),
                            who(thief, pt), who(victim, pv), where, pv.display);
                    case "grief" -> write("crime", "Walls torn down", pick(
                            "%s tore down what %s built %s. %s will remember.",
                            "The work of %2$s lies in ruins %3$s. The hand behind it: %1$s."), who(thief, pt), who(victim, pv), where, pv.display);
                    default -> write("crime", "A cruel deed", "%s killed a beloved companion of %s %s. Tempers in %s run hot.", who(thief, pt), who(victim, pv), where, pv.seat);
                }
            } else {
                String what = kind.equals("theft") ? "stole from" : kind.equals("grief") ? "wrecked the work of" : "killed a companion of";
                write("crime", "Trouble at home", "%s %s %s %s.", who(thief, pt), what, who(victim, pv), where);
            }
        }
        save();
    }

    /* ---------------- feuds and wars ---------------- */

    private void raise(People a, People b, double by) {
        String k = key(a, b);
        double before = feuds.getOrDefault(k, 0.0), after = Math.min(100, before + by);
        feuds.put(k, after);
        String pair = a.display + " and " + b.display;
        if (before < TENSE_AT && after >= TENSE_AT) write("feud", "Tension rises", pick(
                "Whispers grow between %s. Merchants raise their prices and guards double their watch.",
                "Old grudges stir between %s. Nobody has drawn a sword yet."), pair);
        if (before < HOSTILE_AT && after >= HOSTILE_AT) write("feud", "Hostility", pick(
                "Relations between %s have turned hostile. Envoys are sent home and border roads grow empty.",
                "Banners are being sewn in secret, and %s stand on the edge of open war."), pair);
        if (after >= WAR_AT && war == null && warCooldown.getOrDefault(k, 0L) < System.currentTimeMillis()) startWar(a, b, "The feud boiled over");
    }

    private void calm(People a, People b, double by) {
        String k = key(a, b);
        feuds.put(k, Math.max(0, feuds.getOrDefault(k, 0.0) - by));
    }

    private void startWar(People a, People b, String why) {
        long now = System.currentTimeMillis();
        war = new JsonObject();
        war.addProperty("a", a.name());
        war.addProperty("b", b.name());
        war.addProperty("start", now);
        war.addProperty("end", now + WAR_MS);
        war.addProperty("scoreA", 0);
        war.addProperty("scoreB", 0);
        heart(-5);
        write("war", "Border War!", "%s. %s and %s are at war for the next hour. Every kill between them counts. The Heart of Everwyn trembles.",
                why, a.display.substring(0, 1).toUpperCase(Locale.ROOT) + a.display.substring(1), b.display);
    }

    private boolean warBetween(People x, People y) {
        String a = war.get("a").getAsString(), b = war.get("b").getAsString();
        return (a.equals(x.name()) && b.equals(y.name())) || (a.equals(y.name()) && b.equals(x.name()));
    }

    private String warScore() {
        People a = People.valueOf(war.get("a").getAsString()), b = People.valueOf(war.get("b").getAsString());
        return a.plain() + " " + war.get("scoreA").getAsInt() + " to " + war.get("scoreB").getAsInt() + " " + b.plain();
    }

    private void endWar() {
        People a = People.valueOf(war.get("a").getAsString()), b = People.valueOf(war.get("b").getAsString());
        int sa = war.get("scoreA").getAsInt(), sb = war.get("scoreB").getAsInt();
        String score = warScore();
        if (sa == sb) write("war", "The war ends", "The Border War between %s and %s ends in a stalemate (%s). Both sides count their dead.", a.display, b.display, score);
        else {
            People w = sa > sb ? a : b, l = sa > sb ? b : a;
            write("war", "Victory for " + w.plain(), pick(
                    "The Border War is over. %s stands victorious over %s (%s). Their name rings through %s.",
                    "%s won the Border War against %s (%s). Feasts are held in %s tonight."), w.display, l.display, score, w.seat);
        }
        String k = key(a, b);
        feuds.put(k, 40.0);
        warCooldown.put(k, System.currentTimeMillis() + WAR_COOLDOWN_MS);
        war = null;
    }

    /* ---------------- rivals ---------------- */

    private void rivalry(String killer, String victim) {
        boolean kFirst = killer.compareToIgnoreCase(victim) < 0;
        String k = (kFirst ? killer + "|" + victim : victim + "|" + killer).toLowerCase(Locale.ROOT);
        JsonObject r = rivals.computeIfAbsent(k, x -> {
            JsonObject o = new JsonObject();
            o.addProperty("a", kFirst ? killer : victim);
            o.addProperty("b", kFirst ? victim : killer);
            o.addProperty("ka", 0);
            o.addProperty("kb", 0);
            return o;
        });
        String f = r.get("a").getAsString().equalsIgnoreCase(killer) ? "ka" : "kb";
        r.addProperty(f, r.get(f).getAsInt() + 1);
        r.addProperty("last", System.currentTimeMillis());
        int total = r.get("ka").getAsInt() + r.get("kb").getAsInt();
        String score = r.get("a").getAsString() + " " + r.get("ka").getAsInt() + " to " + r.get("kb").getAsInt() + " " + r.get("b").getAsString();
        if (total == 2) write("rival", "A rivalry is born", "%s and %s have now drawn blood twice. This is no longer an accident (%s).", killer, victim, score);
        else if (total == 4) write("rival", "Blood feud", "The blood feud between %s and %s deepens (%s). Choose your side carefully.", killer, victim, score);
        else if (total == 7) write("rival", "Nemesis", "%s and %s are sworn nemeses (%s). The bards have run out of rhymes.", killer, victim, score);
    }

    /* ---------------- the Heart of Everwyn ---------------- */

    private static int band(double h) {
        int b = 0;
        for (int t : HEART_BANDS) if (h < t) b++;
        return b;
    }

    private void heart(double by) {
        heart = Math.max(0, Math.min(100, heart + by));
        int nb = band(heart);
        if (nb == heartBand) return;
        boolean worse = nb > heartBand;
        heartBand = nb;
        String[] down = {
                "", // not used
                "A few golden leaves fall from the Heart of Everwyn. The elders say it is nothing. They are lying.",
                "The Heart of Everwyn's light dims. Crops grow slower near its roots, and the old courts call for an end to bloodshed.",
                "Cracks spread through the bark of the Heart of Everwyn. Strange creatures are seen at night, and every people blames another.",
                "The Heart of Everwyn is dying. Its branches go dark one by one. Only great deeds or a long peace can save it now.",
                "The Heart of Everwyn has nearly gone out. The world holds its breath."};
        String[] up = {
                "The Heart of Everwyn blazes with light again. For now, the world is in balance.",
                "New leaves bud on the Heart of Everwyn. The peoples feel hope for the first time in a long while.",
                "The Heart of Everwyn's glow returns. Its roots warm the soil again.",
                "The cracks in the Heart of Everwyn stop spreading. It is still weak, but it lives.",
                "A faint pulse returns to the Heart of Everwyn."};
        if (worse) write("heart", "Omen", down[Math.min(nb, down.length - 1)]);
        else write("heart", "The Heart recovers", up[Math.min(nb, up.length - 1)]);
    }

    /* ---------------- timers ---------------- */

    private synchronized void tick() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        if (war != null && now >= war.get("end").getAsLong()) { endWar(); changed = true; }
        if (now - lastPeace >= 3_600_000L) { // every hour tempers cool; an hour with no PvP also heals the Heart
            lastPeace = now;
            if (now - lastPvp >= 3_600_000L) heart(0.5);
            feuds.replaceAll((k, v) -> Math.max(0, v - 3));
            changed = true;
        }
        if (changed) save();
    }

    /* ---------------- writing it down ---------------- */

    private String pick(String... options) {
        return options[rnd.nextInt(options.length)];
    }

    private static String place(ServerPlayerEntity p) {
        String dim = p.getWorld().getRegistryKey().getValue().toString();
        String w = dim.endsWith("overworld") ? "" : " in the " + LedgerBridge.dimShort(dim);
        return "near " + (int) p.getX() + ", " + (int) p.getZ() + w;
    }

    /** Adds an entry to the Chronicle and announces it. Thread-safe. */
    private synchronized void write(String kind, String title, String format, Object... args) {
        String text = args.length == 0 ? format : String.format(Locale.ROOT, format, args);
        text = text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
        JsonObject e = new JsonObject();
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("kind", kind);
        e.addProperty("title", title);
        e.addProperty("text", text);
        chronicle.addFirst(e);
        while (chronicle.size() > 1500) chronicle.pollLast();
        announce(kind, title, text);
    }

    private void announce(String kind, String title, String text) {
        events.add("event", null, "Chronicle: " + title + ". " + text);
        if (!cfg.loreBroadcast) return;
        long now = System.currentTimeMillis();
        boolean big = kind.equals("war") || kind.equals("calling") || kind.equals("chapter") || kind.equals("heart") || kind.equals("feud") || kind.equals("hero") || kind.equals("owner") || kind.equals("rival");
        if (!big && now - lastBroadcast < 3 * 60_000L) return; // keep chat readable: small news at most every 3 minutes
        lastBroadcast = now;
        Text msg = Text.literal("✦ " + title + " ✦ ").formatted(Formatting.GOLD, Formatting.BOLD)
                .append(Text.literal(text).formatted(Formatting.YELLOW).styled(s -> s.withBold(false).withItalic(true)));
        server.execute(() -> server.getPlayerManager().broadcast(msg, false));
        Discord.send("event", ":scroll: **" + Discord.clean(title) + "**: " + Discord.clean(text), null, null);
    }

    /* ---------------- owner controls ---------------- */

    synchronized String post(String title, String text, boolean announce) {
        title = title == null ? "" : title.trim();
        text = text == null ? "" : text.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("Write something for the Chronicle");
        if (title.isEmpty()) title = "From the Chronicle";
        if (title.length() > 60 || text.length() > 600) throw new IllegalArgumentException("Keep it shorter (title 60, text 600 letters)");
        JsonObject e = new JsonObject();
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("kind", "owner");
        e.addProperty("title", title);
        e.addProperty("text", text);
        chronicle.addFirst(e);
        if (announce) {
            boolean was = cfg.loreBroadcast;
            cfg.loreBroadcast = true;
            announce("owner", title, text);
            cfg.loreBroadcast = was;
        } else events.add("event", null, "Chronicle: " + title + ". " + text);
        save();
        return "Added to the Chronicle" + (announce ? " and announced" : "");
    }

    synchronized String declareWar(String a, String b) {
        People pa = People.valueOf(a), pb = People.valueOf(b);
        if (pa == pb) throw new IllegalArgumentException("Pick two different peoples");
        if (war != null) throw new IllegalArgumentException("A war is already going on");
        feuds.put(key(pa, pb), Math.max(WAR_AT, feuds.getOrDefault(key(pa, pb), 0.0)));
        startWar(pa, pb, "By decree of the realm");
        save();
        return "War declared";
    }

    synchronized String endWarNow() {
        if (war == null) throw new IllegalArgumentException("There's no war going on");
        endWar();
        save();
        return "War ended";
    }

    synchronized String setHeart(double value) {
        heart(Math.max(0, Math.min(100, value)) - heart);
        save();
        return "The Heart of Everwyn is now at " + Math.round(heart) + "%";
    }

    synchronized String calmAll() {
        feuds.replaceAll((k, v) -> 0.0);
        write("feud", "A great peace", "Envoys of every people meet beneath the Heart of Everwyn. Old grudges are set aside, for now.");
        save();
        return "All feuds calmed";
    }

    /* ---------------- used by the story (chapters and callings) ---------------- */

    /** The people a player belongs to, if known. */
    People peopleFor(String name) {
        return peopleOf(name);
    }

    People peopleFor(ServerPlayerEntity p) {
        return people(p);
    }

    /** Writes a Chronicle entry and announces it like any other. */
    void chronicle(String kind, String title, String text) {
        write(kind, title, "%s", text);
    }

    /** Writes a Chronicle entry without announcing it in chat (the story already told the players). */
    synchronized void chronicleQuiet(String kind, String title, String text) {
        JsonObject e = new JsonObject();
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("kind", kind);
        e.addProperty("title", title);
        e.addProperty("text", text);
        chronicle.addFirst(e);
        while (chronicle.size() > 1500) chronicle.pollLast();
        events.add("event", null, "Chronicle: " + title + ". " + text);
        save();
    }

    synchronized void storyHeart(double by) {
        if (by != 0) heart(by);
        save();
    }

    synchronized void storyFeud(String a, String b, double by) {
        People pa = parse(a), pb = parse(b);
        if (pa == null || pb == null || pa == pb || by == 0) return;
        if (by > 0) raise(pa, pb, by);
        else calm(pa, pb, -by);
        save();
    }

    synchronized void storyWar(String a, String b, String why) {
        People pa = parse(a), pb = parse(b);
        if (pa == null || pb == null || pa == pb || war != null) return;
        startWar(pa, pb, why);
        save();
    }

    static People parse(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return People.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    synchronized double heartNow() {
        return heart;
    }

    synchronized Map<String, Double> feudsNow() {
        return new LinkedHashMap<>(feuds);
    }

    synchronized double feud(People a, People b) {
        return feuds.getOrDefault(key(a, b), 0.0);
    }

    synchronized boolean atWar() {
        return war != null;
    }

    /** Chronicle entries since a time, oldest first (for the chapter summary). */
    synchronized List<JsonObject> chronicleSince(long since) {
        List<JsonObject> out = new java.util.ArrayList<>();
        for (JsonObject e : chronicle) if (e.get("time").getAsLong() >= since) out.add(0, e.deepCopy());
        return out;
    }

    /* ---------------- app ---------------- */

    synchronized JsonObject json() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", cfg.loreEnabled);
        o.addProperty("broadcast", cfg.loreBroadcast);
        o.addProperty("heart", Math.round(heart * 10) / 10.0);
        JsonArray fs = new JsonArray();
        People[] ps = People.values();
        for (int i = 0; i < ps.length; i++) for (int j = i + 1; j < ps.length; j++) {
            JsonObject f = new JsonObject();
            f.addProperty("a", ps[i].name());
            f.addProperty("b", ps[j].name());
            f.addProperty("value", Math.round(feuds.getOrDefault(key(ps[i], ps[j]), 0.0)));
            fs.add(f);
        }
        o.add("feuds", fs);
        if (war != null) o.add("war", war.deepCopy());
        JsonArray rs = new JsonArray();
        rivals.values().stream()
                .filter(r -> r.get("ka").getAsInt() + r.get("kb").getAsInt() >= 2)
                .sorted((x, y) -> Long.compare(y.get("last").getAsLong(), x.get("last").getAsLong()))
                .limit(12).forEach(r -> rs.add(r.deepCopy()));
        o.add("rivals", rs);
        JsonObject counts = new JsonObject();
        for (People p : ps) counts.addProperty(p.name(), peopleOf.values().stream().filter(v -> v.equals(p.name())).count());
        o.add("members", counts);
        JsonArray ch = new JsonArray();
        chronicle.stream().limit(100).forEach(ch::add);
        o.add("chronicle", ch);
        return o;
    }

    /* ---------------- file ---------------- */

    private synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            heart = o.has("heart") ? o.get("heart").getAsDouble() : 60;
            heartBand = o.has("heartBand") ? o.get("heartBand").getAsInt() : -1;
            lastPvp = o.has("lastPvp") ? o.get("lastPvp").getAsLong() : 0;
            lastPeace = o.has("lastPeace") ? o.get("lastPeace").getAsLong() : 0;
            if (o.has("feuds")) o.getAsJsonObject("feuds").entrySet().forEach(e -> feuds.put(e.getKey(), e.getValue().getAsDouble()));
            if (o.has("warCooldown")) o.getAsJsonObject("warCooldown").entrySet().forEach(e -> warCooldown.put(e.getKey(), e.getValue().getAsLong()));
            if (o.has("war") && o.get("war").isJsonObject()) war = o.getAsJsonObject("war");
            if (o.has("rivals")) o.getAsJsonObject("rivals").entrySet().forEach(e -> rivals.put(e.getKey(), e.getValue().getAsJsonObject()));
            if (o.has("people")) o.getAsJsonObject("people").entrySet().forEach(e -> peopleOf.put(e.getKey(), e.getValue().getAsString()));
            if (o.has("chronicle")) for (var e : o.getAsJsonArray("chronicle")) chronicle.addLast(e.getAsJsonObject());
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Couldn't read {}", file, e);
        }
    }

    synchronized void save() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("heart", heart);
            o.addProperty("heartBand", heartBand);
            o.addProperty("lastPvp", lastPvp);
            o.addProperty("lastPeace", lastPeace);
            JsonObject f = new JsonObject();
            feuds.forEach(f::addProperty);
            o.add("feuds", f);
            JsonObject wc = new JsonObject();
            warCooldown.forEach(wc::addProperty);
            o.add("warCooldown", wc);
            if (war != null) o.add("war", war);
            JsonObject r = new JsonObject();
            rivals.forEach(r::add);
            o.add("rivals", r);
            JsonObject pp = new JsonObject();
            peopleOf.forEach(pp::addProperty);
            o.add("people", pp);
            JsonArray ch = new JsonArray();
            chronicle.forEach(ch::add);
            o.add("chronicle", ch);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(o), StandardCharsets.UTF_8);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Couldn't save {}", file, e);
        }
    }

    static List<String> peopleNames() {
        return java.util.Arrays.stream(People.values()).map(Enum::name).toList();
    }
}
