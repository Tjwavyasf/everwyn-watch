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
                String[] lines = switch (found) {
                    case VALEDORN -> new String[]{
                            "%s knelt beneath the banner of the Iron Crown and rose a subject of Valedorn. Somewhere in the capital, a clerk dipped a quill and added one more name to the long rolls of the ambitious.",
                            "Valedorn has a new son or daughter: %s. The Iron Crown asks only two things of its people, that they build and that they win, and it has never once asked politely."};
                    case AELORIA -> new String[]{
                            "The silver gates of the old courts opened for %s. Elves count their years in centuries, yet they marked this day all the same: a new voice beneath the trees, one more pair of eyes to watch over the failing Heart.",
                            "A lantern of starlight was hung in the high boughs of Aeloria for %s. The elders remember every name. They have already begun to remember this one."};
                    case BRIDGEBORN -> new String[]{
                            "%s was born of earth and stars and belongs fully to neither, as all the Bridgeborn are. The border villages asked no questions. They know what it is to be feared by both crowns.",
                            "Another child of the forbidden blood: %s has come to the border villages. In Valedorn they whisper about it, in Aeloria they look away, and among the Bridgeborn they simply set another place at the table."};
                    case UNDERKIN -> new String[]{
                            "Somewhere under the hills a lantern was lit for %s. The Underkin asked for no oath and offered no crown, only a seat at the long table and one piece of advice: up there, nobody owes you anything.",
                            "%s has gone below. The Underkin owe nothing to either crown, and now neither does %1$s. The tunnels are dark, the deals are quiet, and the hills keep every secret."};
                };
                write("arrival", "A new soul among " + found.display, pick(lines), name);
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

    private static String cap(String s) {
        return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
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
                    write("war", "Blood on the border", pick(
                            "%1$s brought down %2$s %3$s. A cheer went up on one side of the border and a cry of grief on the other. The war stands at %4$s.",
                            "Another life given to the Border War: %2$s fell to %1$s %3$s, and the crows did not wait long. The war stands at %4$s.",
                            "%1$s did not hesitate. %2$s went down %3$s, and somewhere a war drum beat once, for the living. The war stands at %4$s."),
                            who(k, pk), who(v, pv), where, warScore());
                } else {
                    raise(pk, pv, 12);
                    write("pvp", "Steel between peoples", pick(
                            "%1$s cut down %2$s %3$s. By morning the tale had reached %4$s, and it grew darker with every telling.",
                            "Steel rang out %3$s, and when it was quiet again, %2$s lay still. %1$s walked away without looking back. %5$s will not forget that name.",
                            "It was over in moments. %1$s struck, %2$s fell, and %3$s a new grudge took root between two peoples who already had too many.",
                            "They say %2$s never saw the blade coming. %1$s did not stay to watch them fall %3$s. In %4$s, they are already sharpening theirs."),
                            who(k, pk), who(v, pv), where, pv.seat, cap(pv.display));
                }
            } else if (pk != null && pk == pv) {
                heart(-1);
                write("pvp", "Kinslaying", pick(
                        "Blood was spilled within %3$s. %1$s killed their own kin, %2$s, %4$s. The elders say nothing good has ever grown from such a seed.",
                        "%1$s raised a blade against %2$s, one of their own, and struck true %4$s. In %5$s doors were barred that night, and voices were kept low.",
                        "Of all the deaths the Chronicle records, these are the ones it hates to write: %1$s slew %2$s, kin of the same blood, %4$s."),
                        k, v, pk.display, where, pk.seat);
            } else {
                write("pvp", "A life taken", pick(
                        "%1$s killed %2$s %3$s. No banner claims either of them, but the Chronicle remembers all the same.",
                        "%2$s fell to %1$s %3$s. Whatever lay between them, it ended in blood."), who(k, pk), who(v, pv), where);
            }
        }
        save();
    }

    /** Server thread: someone killed a boss-sized creature. */
    void onBossKill(ServerPlayerEntity killer, LivingEntity boss) {
        if (!cfg.loreEnabled) return;
        People pk = people(killer);
        String name = boss.getDisplayName().getString();
        String article = name.matches("(?i)^(the|a|an) .*") ? "" : "the ";
        synchronized (this) {
            heart(BOSSES.contains(Registries.ENTITY_TYPE.getId(boss.getType()).toString()) ? 5 : 3);
            write("hero", "A great beast falls", pick(
                    "%1$s faced %2$s %3$s and lived to tell of it. The beast is dead. Far away, the Heart of Everwyn glowed a little warmer, as if it had been holding its breath.",
                    "They will sing of this in every hall from the Iron Crown's keep to the deepest tunnel under the hills: %1$s slew %2$s %3$s. For one night, even old enemies drank to the same name.",
                    "%4$s is no more. %1$s stood over its body %3$s, bloodied and breathing hard, and the Heart of Everwyn answered with a pulse of light that every people felt in their bones."),
                    who(killer.getGameProfile().getName(), pk), article + name, place(killer), cap(article + name));
            if (pk != null) for (People other : People.values()) if (other != pk) calm(pk, other, 4);
        }
        save();
    }

    static boolean isBoss(LivingEntity e) {
        String id = Registries.ENTITY_TYPE.getId(e.getType()).toString();
        if (BOSSES.contains(id)) return true;
        return e.getMaxHealth() >= 150 || id.contains("boss");
    }

    /** A crime between players (from the theft log: someone took from another player's chest). Any thread. */
    void onCrime(String kind, String thief, String victim, String dim, int x, int y, int z) {
        if (!cfg.loreEnabled) return;
        People pt = peopleOf(thief), pv = peopleOf(victim);
        String where = "near " + x + ", " + z + (dim != null && !dim.endsWith("overworld") ? " in the " + LedgerBridge.dimShort(dim) : "");
        synchronized (this) {
            heart(-0.5);
            if (pt != null && pv != null && pt != pv) {
                raise(pt, pv, kind.equals("theft") ? 6 : kind.equals("grief") ? 8 : 10);
                switch (kind) {
                    case "theft" -> write("crime", "Thieves in the night", pick(
                            "In the dark, %1$s slipped into the stores of %2$s %3$s and left heavier than they came. %4$s calls it theft. Others, quietly, call it tribute.",
                            "Chests were opened %3$s that should have stayed shut. The goods belonged to %2$s; the hands that took them belonged to %1$s. %4$s has started asking questions, and it does not ask gently.",
                            "By the time %2$s noticed, the chests were half empty and %1$s was long gone %3$s. In %5$s, the story is told with clenched fists."),
                            who(thief, pt), who(victim, pv), where, cap(pv.display), pv.seat);
                    case "grief" -> write("crime", "Walls torn down", pick(
                            "What %2$s built %3$s, %1$s tore down, stone by stone. When %2$s came home there was only rubble and silence. %4$s will remember.",
                            "Someone wanted %2$s to know they were not safe %3$s. The walls came down, and the hands behind it were %1$s's. The news is spreading through %5$s like fire through dry grass.",
                            "Days of work were undone in an hour %3$s. %1$s left the home of %2$s in ruins, and every stone that fell is now a reason for %4$s to hate."),
                            who(thief, pt), who(victim, pv), where, cap(pv.display), pv.seat);
                    default -> write("crime", "A cruel deed", pick(
                            "%1$s killed a creature that %2$s loved %3$s. There are crimes the law forgets and crimes a people never does. This is the second kind.",
                            "A faithful companion of %2$s lies dead %3$s, and %1$s is to blame. In %4$s, tempers run hot tonight."),
                            who(thief, pt), who(victim, pv), where, pv.seat);
                }
            } else {
                String what = kind.equals("theft") ? "stole from" : kind.equals("grief") ? "wrecked what was built by" : "killed a companion of";
                write("crime", "Trouble at home", pick(
                        "%1$s %2$s %3$s %4$s. Even among one's own, it seems, not everyone can be trusted.",
                        "It was not an enemy this time: %1$s %2$s %3$s %4$s. The worst wounds are always the ones that come from close by."),
                        who(thief, pt), what, who(victim, pv), where);
            }
        }
        save();
    }

    /* ---------------- feuds and wars ---------------- */

    private void raise(People a, People b, double by) {
        String k = key(a, b);
        double before = feuds.getOrDefault(k, 0.0), after = Math.min(100, before + by);
        feuds.put(k, after);
        String A = cap(a.display), B = b.display;
        if (before < TENSE_AT && after >= TENSE_AT) write("feud", "Tension rises", pick(
                "The roads between %1$s and %2$s grew quieter this week. Merchants found reasons to stay home, and guards found reasons to stand a little closer to the gates. Nobody has drawn a sword. Yet.",
                "Old grudges are stirring. %1$s and %2$s tell the same story in their taverns, but in each telling the other side is to blame.",
                "%1$s and %2$s still trade, still nod to each other on the road. But the smiles have grown thin, and everyone has started counting who owes what."), A, B);
        if (before < HOSTILE_AT && after >= HOSTILE_AT) write("feud", "Hostility", pick(
                "Envoys were sent home. Trade stopped. Between %1$s and %2$s there is now a silence heavier than any shouting, and in secret, on both sides, banners are being sewn.",
                "%1$s and %2$s no longer pretend. Insults are carved into the border stones, and children are told to come home before dark. The next spark will start a fire.",
                "In the halls of %1$s, the name of %2$s is now spoken like a curse. Blades are being sharpened in the open. Everyone can feel the storm coming."), A, B);
        if (after >= WAR_AT && war == null && warCooldown.getOrDefault(k, 0L) < System.currentTimeMillis()) startWar(a, b, pick(
                "The feud could hold no longer",
                "One insult too many, one body too many",
                "No one remembers who struck first, and no one cares anymore"));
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
        write("war", "Border War!", pick(
                "%1$s. Horns sounded across the borderlands, and %2$s marched against %3$s. For one hour the land belongs to whoever can hold it, and every life taken between them will be counted. The Heart of Everwyn trembles.",
                "%1$s. The banners sewn in secret are flying now. %2$s and %3$s are at war, and for the next hour every blade between them is drawn for keeps. Somewhere beneath it all, the Heart of Everwyn shudders."),
                why, cap(a.display), b.display);
    }

    private boolean warBetween(People x, People y) {
        String a = war.get("a").getAsString(), b = war.get("b").getAsString();
        return (a.equals(x.name()) && b.equals(y.name())) || (a.equals(y.name()) && b.equals(x.name()));
    }

    private String warScore() {
        People a = People.valueOf(war.get("a").getAsString()), b = People.valueOf(war.get("b").getAsString());
        return a.plain() + " " + war.get("scoreA").getAsInt() + ", " + b.plain() + " " + war.get("scoreB").getAsInt();
    }

    private void endWar() {
        People a = People.valueOf(war.get("a").getAsString()), b = People.valueOf(war.get("b").getAsString());
        int sa = war.get("scoreA").getAsInt(), sb = war.get("scoreB").getAsInt();
        String score = warScore();
        if (sa == sb) write("war", "The war ends", pick(
                "The Border War between %1$s and %2$s ended as it began: in blood, with nothing settled (%3$s). Both sides counted their dead and swore the next time would be different.",
                "When the horns fell silent, neither %1$s nor %2$s could claim the field (%3$s). The dead were buried on both sides of the border, and the grudge was buried with them, but not very deep."),
                cap(a.display), b.display, score);
        else {
            People w = sa > sb ? a : b, l = sa > sb ? b : a;
            write("war", "Victory for " + w.plain(), pick(
                    "The Border War is over. %1$s stands victorious over %2$s (%3$s). In %4$s the bells rang until dawn; across the border, the dead were counted in silence.",
                    "When the last horn faded, %1$s held the field and %2$s withdrew to lick its wounds (%3$s). Victory feasts were laid in %4$s, and somewhere, someone is already planning revenge.",
                    "History is written by those still standing, and this time that was %1$s (%3$s). %5$s will tell a different story, but they will tell it quietly, for now."),
                    cap(w.display), l.display, score, w.seat, cap(l.display));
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
        String score = r.get("a").getAsString() + " " + r.get("ka").getAsInt() + ", " + r.get("b").getAsString() + " " + r.get("kb").getAsInt();
        if (total == 2) write("rival", "A rivalry is born", pick(
                "%1$s and %2$s have drawn each other's blood twice now (%3$s). Once is chance. Twice is a story.",
                "It has happened again between %1$s and %2$s (%3$s). The Chronicle has started a page just for the two of them."), killer, victim, score);
        else if (total == 4) write("rival", "Blood feud", pick(
                "The feud between %1$s and %2$s has a life of its own now (%3$s). Friends have started choosing sides, and strangers have started placing bets.",
                "Four deaths lie between %1$s and %2$s (%3$s). Neither will say how it started. Neither will be the one to stop."), killer, victim, score);
        else if (total == 7) write("rival", "Nemesis", pick(
                "%1$s and %2$s are bound together by blood, seven deaths deep (%3$s). Whatever happens to one is now the other's business. The bards have a word for this: nemesis.",
                "Seven times now (%3$s). %1$s and %2$s have become something the old songs warn about: two people who cannot live in the same world, and cannot stop meeting in it."), killer, victim, score);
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
        String[][] down = {
                {""}, // not used
                {"A few golden leaves drifted down from the Heart of Everwyn today, far too early in the season. The elders say it means nothing. The elders are lying.",
                        "For a single breath, the light of the Heart of Everwyn flickered. Those who saw it did not speak of it, but they did not sleep well either."},
                {"The light of the Heart of Everwyn is dimming. Crops grow slower near its roots, wells taste of iron, and in the old courts the elves have begun to sing the songs of mourning, very softly.",
                        "The great tree at the center of the world is tired. Its glow, once bright enough to read by at midnight, has faded to the color of a dying ember. Every people blames another."},
                {"Cracks have opened in the bark of the Heart of Everwyn, and something dark weeps from them. Strange creatures prowl the nights now, and every people points at another and says: this is your fault.",
                        "The Heart of Everwyn groans in the wind like an old ship. Its lower branches have gone black. Children are kept indoors after dark, and no one will say why."},
                {"The Heart of Everwyn is dying. Its branches go dark one by one, like windows in a city at night. Only great deeds, or a long and honest peace, can save it now.",
                        "The roots of the Heart of Everwyn have begun to wither. The land itself feels thinner, as though the world were a page being slowly erased. If nothing changes, there will be nothing left to fight over."},
                {"The Heart of Everwyn has nearly gone out. A single faint light still pulses at its core, slower and slower. The whole world is holding its breath."}};
        String[][] up = {
                {"The Heart of Everwyn blazes with light again, gold from root to crown. Birds have returned to its branches. For now, the world is in balance, and for now is all anyone is promised.",
                        "Light pours from the Heart of Everwyn like sunrise. Even the oldest elves cannot remember it shining so bright. Whatever the peoples did, it was enough."},
                {"New leaves are budding on the Heart of Everwyn, small and green and stubborn. For the first time in a long while, the peoples of Everwyn dare to hope.",
                        "The Heart of Everwyn stirs, and its glow climbs higher. In the border villages someone laughed in the street, and nobody told them to be quiet."},
                {"The warm glow of the Heart of Everwyn has returned. Its roots warm the soil again, and the harvest will not fail this year.",
                        "The cracks in the bark of the Heart of Everwyn are closing, slowly, like a wound beginning to heal."},
                {"The cracks in the Heart of Everwyn have stopped spreading. It is still weak, still grey at the edges, but it lives, and the darkness has stopped gaining ground.",
                        "The Heart of Everwyn is no longer getting worse. It is not much, but after so many bad days, it feels like a victory."},
                {"A faint pulse has returned to the Heart of Everwyn, like a heartbeat under cold skin. It is not saved. But it is not lost."}};
        if (worse) write("heart", "Omen", pick(down[Math.min(nb, down.length - 1)]));
        else write("heart", "The Heart recovers", pick(up[Math.min(nb, up.length - 1)]));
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

    /** Where and when, told like a story: "in the dark forest under the moon, near 120, -40". The player is there, so the chunk is loaded. */
    private static String place(ServerPlayerEntity p) {
        String dim = p.getWorld().getRegistryKey().getValue().toString();
        String coords = (int) p.getX() + ", " + (int) p.getZ();
        String biome = "";
        try {
            biome = p.getWorld().getBiome(p.getBlockPos()).getKey().map(k -> k.getValue().getPath()).orElse("").replace('_', ' ');
        } catch (Exception ignored) {
            // unknown biome
        }
        if (dim.endsWith("the_nether")) return (biome.isEmpty() ? "in the burning depths of the Nether" : "among the " + biome + " of the Nether") + ", near " + coords;
        if (dim.endsWith("the_end")) return "at the edge of the world, in the End, near " + coords;
        if (!dim.endsWith("overworld")) return "in the " + LedgerBridge.dimShort(dim) + ", near " + coords;
        long time = p.getWorld().getTimeOfDay() % 24000L;
        String when = time >= 22500 || time < 500 ? " at dawn" : time >= 11500 && time < 13500 ? " at dusk" : time >= 13500 ? " under the moon" : "";
        String where = biome.isEmpty() ? "in the wilds" : (biome.matches(".*(ocean|river|beach|shore).*") ? "by the " : "in the ") + biome;
        if (p.getY() < 30 && !biome.contains("cave")) where = "deep beneath the " + (biome.isEmpty() ? "earth" : biome);
        return where + (p.getY() < 30 ? "" : when) + ", near " + coords;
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
        write("feud", "A great peace", "Beneath the boughs of the Heart of Everwyn, the envoys of all four peoples met in silence and laid their weapons on its roots. No one forgave anything. No one forgot anything. But for now, by common oath, the swords stay sheathed.");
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
        chronicle.stream().limit(400).forEach(ch::add);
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
