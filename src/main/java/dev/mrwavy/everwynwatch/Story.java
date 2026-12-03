package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

/**
 * Story chapters. The owner writes a chapter (about two weeks): a story intro and a list of "callings" (tasks).
 * Every day, once enough players are online, the server hands out callings in order to everyone, one people,
 * one random player or a named player, and tracks them (items in inventory, kills, player kills, mined blocks,
 * visiting a place, keeping the peace). Doing it in time gives the reward and the owner's success lines; missing
 * it gives the failure lines. Either way the lore changes (Heart, feuds, war) and a follow-up calling can be sent,
 * so the story branches. When the owner's callings run out the server writes its own from what's going on.
 * At the end the owner gets a full summary to write the next chapter from.
 * Runs on the server thread (events and tick); the web thread only reads json(). State: config/everwyn-watch-story.json.
 */
final class Story {
    static final Set<String> GOALS = Set.of("item", "kill", "pvp", "mine", "visit", "peace");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long DAY = 86_400_000L, HOUR = 3_600_000L;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("MMM d HH:mm").withZone(ZoneId.systemDefault());

    private final MinecraftServer server;
    private final Lore lore;
    private final EventLog events;
    private final Path file;
    private final Random rnd = new Random();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Everwyn story save");
        t.setDaemon(true);
        return t;
    });

    /** The owner's written callings (kept between chapters). */
    private final List<JsonObject> pool = new ArrayList<>();
    private JsonObject chapter; // null = no chapter running
    private final List<JsonObject> archive = new ArrayList<>(); // finished chapters with their summary
    private final Map<String, JsonArray> pendingRewards = new LinkedHashMap<>(); // lowercase name -> rewards to give at next join
    private int nextId = 1;
    private int ticks;

    private record Line(long at, long seq, Predicate<ServerPlayerEntity> who, Text text, Text subtitle) {}
    private final PriorityQueue<Line> lines = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.seq, b.seq));
    private long lineSeq;

    Story(MinecraftServer server, Lore lore, EventLog events, Path file) {
        this.server = server;
        this.lore = lore;
        this.events = events;
        this.file = file;
        load();
    }

    /* ======================= ticking ======================= */

    /** Server thread, every tick. */
    void tick() {
        long now = System.currentTimeMillis();
        while (!lines.isEmpty() && lines.peek().at <= now) deliver(lines.poll());
        if (++ticks < 100) return; // the rest every 5 seconds
        ticks = 0;
        synchronized (this) {
            if (chapter == null) return;
            boolean changed = false;
            for (JsonObject c : active()) {
                String goal = c.get("goal").getAsString();
                if (goal.equals("item")) changed |= checkItems(c);
                else if (goal.equals("visit")) changed |= checkVisit(c);
                if (!c.get("state").getAsString().equals("active")) continue;
                long deadline = c.get("deadline").getAsLong(), issued = c.get("issued").getAsLong();
                if (now >= deadline) {
                    if (goal.equals("peace")) succeed(c, onlineMatching(c));
                    else fail(c, null);
                    changed = true;
                    continue;
                }
                long len = deadline - issued;
                if (!c.has("remindHalf") && now >= issued + len / 2 && len >= 40 * 60_000L) {
                    c.addProperty("remindHalf", true);
                    remind(c);
                    changed = true;
                } else if (!c.has("remindEnd") && deadline - now <= 10 * 60_000L && len >= 30 * 60_000L) {
                    c.addProperty("remindEnd", true);
                    remind(c);
                    changed = true;
                }
            }
            if (now >= chapter.get("end").getAsLong()) {
                endChapter("The chapter's time is up");
                return;
            }
            changed |= maybeIssue(now);
            if (changed) save();
        }
    }

    private boolean maybeIssue(long now) {
        String today = LocalDate.now().toString();
        if (!today.equals(str(chapter, "today"))) {
            chapter.addProperty("today", today);
            chapter.addProperty("issuedToday", 0);
        }
        int perDay = chapter.get("perDay").getAsInt();
        if (chapter.get("issuedToday").getAsInt() >= perDay) return false;
        if (server.getCurrentPlayerCount() < chapter.get("minPlayers").getAsInt()) return false;
        if (now - chapter.get("lastIssue").getAsLong() < 45 * 60_000L) return false; // space them out
        if (active().size() >= 3) return false;
        JsonObject def = nextFromPool();
        boolean generated = false;
        if (def == null && chapter.get("auto").getAsBoolean()) {
            def = generate();
            generated = true;
        }
        if (def == null) return false;
        if (issue(def, null, generated, 0) == null) return false;
        chapter.addProperty("issuedToday", chapter.get("issuedToday").getAsInt() + 1);
        return true;
    }

    /** The owner's next unused calling (in written order) that fits today and has someone online to take it. */
    private JsonObject nextFromPool() {
        int day = day();
        long start = chapter.get("start").getAsLong();
        for (JsonObject d : pool) {
            if (d.has("usedAt") && d.get("usedAt").getAsLong() >= start) continue;
            if (bool(d, "followUpOnly")) continue;
            if (num(d, "fromDay", 1) > day) continue;
            if (!someoneFor(str(d, "target"))) continue;
            return d;
        }
        return null;
    }

    private boolean someoneFor(String target) {
        if (target.equals("everyone") || target.equals("random")) return server.getCurrentPlayerCount() > 0;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) if (targets(target, p)) return true;
        return false;
    }

    /* ======================= handing out ======================= */

    /** Creates a live calling from a written one and tells the players. Returns null if nobody can take it. */
    private JsonObject issue(JsonObject def, String targetOverride, boolean generated, long delay) {
        String target = targetOverride != null && !targetOverride.isBlank() ? targetOverride : str(def, "target");
        if (target.equals("random")) {
            List<ServerPlayerEntity> on = server.getPlayerManager().getPlayerList();
            if (on.isEmpty()) return null;
            target = "player:" + on.get(rnd.nextInt(on.size())).getGameProfile().getName();
        }
        if (!someoneFor(target)) return null;
        long now = System.currentTimeMillis();
        JsonObject c = def.deepCopy();
        c.remove("usedAt");
        c.addProperty("uid", "L" + (nextId++));
        if (def.has("id")) c.addProperty("defId", def.get("id").getAsString());
        c.addProperty("generated", generated);
        c.addProperty("target", target);
        c.addProperty("issued", now);
        c.addProperty("day", day());
        c.addProperty("deadline", now + Math.round(dbl(def, "hours", 2) * HOUR));
        c.addProperty("progress", 0);
        c.add("helpers", new JsonObject());
        c.addProperty("state", "active");
        chapter.getAsJsonArray("callings").add(c);
        if (def.has("id")) def.addProperty("usedAt", now);
        chapter.addProperty("lastIssue", now);

        final String tgt = target;
        Predicate<ServerPlayerEntity> who = p -> targets(tgt, p);
        long t = delay;
        title(who, t, Text.literal(str(c, "title")).formatted(Formatting.GOLD), Text.literal("A calling for " + targetName(tgt)).formatted(Formatting.YELLOW));
        say(who, t, Text.literal("✦ A calling: " + str(c, "title") + " ✦").formatted(Formatting.GOLD, Formatting.BOLD));
        for (String line : str(c, "story").split("\\n")) {
            if (line.isBlank()) continue;
            t += 2500;
            say(who, t, Text.literal(line.trim()).formatted(Formatting.YELLOW, Formatting.ITALIC));
        }
        t += 2500;
        say(who, t, Text.literal("➤ " + goalText(c) + " · " + left(c.get("deadline").getAsLong() - now) + " to do it").formatted(Formatting.WHITE)
                .append(Text.literal(rewardText(c).isEmpty() ? "" : " · Reward: " + rewardText(c)).formatted(Formatting.GREEN))
                .append(Text.literal("  (type /calling to check)").formatted(Formatting.GRAY)));
        events.add("event", null, "Calling sent to " + targetName(target) + ": " + str(c, "title") + " (" + goalText(c) + ")");
        return c;
    }

    /* ======================= tracking ======================= */

    /** Server thread: any living thing killed by a player. */
    synchronized void onKill(ServerPlayerEntity killer, LivingEntity dead) {
        if (chapter == null) return;
        boolean changed = false;
        if (dead instanceof ServerPlayerEntity victim) {
            Lore.People pk = lore.peopleFor(killer), pv = lore.peopleFor(victim);
            JsonObject st = chapter.getAsJsonObject("stats");
            String k = (pk == null ? "UNKNOWN" : pk.name()) + ">" + (pv == null ? "UNKNOWN" : pv.name());
            JsonObject pvp = st.getAsJsonObject("pvp");
            pvp.addProperty(k, num(pvp, k, 0) + 1);
            JsonObject killers = st.getAsJsonObject("killers");
            String kn = killer.getGameProfile().getName();
            killers.addProperty(kn, num(killers, kn, 0) + 1);
            changed = true;
            for (JsonObject c : active()) {
                if (!targets(str(c, "target"), killer)) continue;
                String goal = str(c, "goal"), thing = str(c, "thing");
                boolean right = thing.isEmpty() || (pv != null && pv.name().equals(thing));
                if (!right) continue;
                if (goal.equals("pvp")) count(c, killer, 1);
                else if (goal.equals("peace")) fail(c, kn + " killed " + victim.getGameProfile().getName());
            }
        } else {
            String id = Registries.ENTITY_TYPE.getId(dead.getType()).toString();
            for (JsonObject c : active()) {
                if (!str(c, "goal").equals("kill") || !targets(str(c, "target"), killer)) continue;
                String thing = str(c, "thing");
                if (thing.equals(id) || (thing.equals("hostile") && dead instanceof Monster)) {
                    count(c, killer, 1);
                    changed = true;
                }
            }
        }
        if (changed) save();
    }

    /** Server thread: a player broke a block. */
    synchronized void onMine(ServerPlayerEntity p, String blockId) {
        if (chapter == null) return;
        boolean changed = false;
        for (JsonObject c : active()) {
            if (str(c, "goal").equals("mine") && str(c, "thing").equals(blockId) && targets(str(c, "target"), p)) {
                count(c, p, 1);
                changed = true;
            }
        }
        if (changed) save();
    }

    private void count(JsonObject c, ServerPlayerEntity p, int by) {
        String name = p.getGameProfile().getName();
        JsonObject h = c.getAsJsonObject("helpers");
        h.addProperty(name, num(h, name, 0) + by);
        int prog = c.get("progress").getAsInt() + by;
        c.addProperty("progress", prog);
        int need = num(c, "count", 1);
        if (prog >= need) {
            List<String> who = new ArrayList<>(h.keySet());
            succeed(c, who);
        } else if (need >= 5 && prog == need / 2) {
            say(q -> targets(str(c, "target"), q), 0, Text.literal("⌛ " + str(c, "title") + ": halfway there (" + prog + "/" + need + ")").formatted(Formatting.GOLD));
        }
    }

    private boolean checkItems(JsonObject c) {
        Item item = Registries.ITEM.get(new Identifier(str(c, "thing")));
        int need = num(c, "count", 1), best = c.get("progress").getAsInt();
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (!targets(str(c, "target"), p)) continue;
            int have = p.getInventory().count(item);
            if (have >= need) {
                if (bool(c, "take")) take(p.getInventory(), item, need);
                c.addProperty("progress", need);
                c.getAsJsonObject("helpers").addProperty(p.getGameProfile().getName(), need);
                succeed(c, List.of(p.getGameProfile().getName()));
                return true;
            }
            best = Math.max(best, have);
        }
        if (best != c.get("progress").getAsInt()) {
            c.addProperty("progress", best);
            return true;
        }
        return false;
    }

    private static void take(PlayerInventory inv, Item item, int amount) {
        for (int i = 0; i < inv.size() && amount > 0; i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isOf(item)) continue;
            int n = Math.min(amount, s.getCount());
            s.decrement(n);
            amount -= n;
        }
        inv.markDirty();
    }

    private boolean checkVisit(JsonObject c) {
        String dim = str(c, "dim").isEmpty() ? "minecraft:overworld" : str(c, "dim");
        double x = dbl(c, "x", 0), z = dbl(c, "z", 0), r = Math.max(2, dbl(c, "radius", 10));
        List<String> there = new ArrayList<>();
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (!targets(str(c, "target"), p) || !p.getWorld().getRegistryKey().getValue().toString().equals(dim)) continue;
            double dx = p.getX() - x, dz = p.getZ() - z;
            if (dx * dx + dz * dz <= r * r) there.add(p.getGameProfile().getName());
        }
        if (there.isEmpty()) return false;
        there.forEach(n -> c.getAsJsonObject("helpers").addProperty(n, 1));
        c.addProperty("progress", 1);
        succeed(c, there);
        return true;
    }

    /* ======================= outcomes ======================= */

    private static final String[] WIN_LINES = {
            "It is done. The Chronicle will remember who answered.",
            "The story moves the way it was meant to.",
            "Well done. Somewhere, the Heart of Everwyn beats a little stronger."};
    private static final String[] LOSE_LINES = {
            "So... you chose your own path.",
            "That wasn't supposed to happen this way.",
            "The story bends, and goes on without you."};

    private void succeed(JsonObject c, List<String> rewardees) {
        if (!str(c, "state").equals("active")) return;
        c.addProperty("state", "done");
        c.addProperty("finished", System.currentTimeMillis());
        JsonArray by = new JsonArray();
        rewardees.forEach(by::add);
        c.add("doneBy", by);
        String tgt = str(c, "target");
        Predicate<ServerPlayerEntity> who = p -> targets(tgt, p) || rewardees.stream().anyMatch(n -> n.equalsIgnoreCase(p.getGameProfile().getName()));
        long t = 0;
        say(who, t, Text.literal("✦ Calling complete: " + str(c, "title") + " ✦").formatted(Formatting.GREEN, Formatting.BOLD));
        for (String line : linesOf(c, "winLines", WIN_LINES)) say(who, t += 2500, Text.literal(line).formatted(Formatting.YELLOW, Formatting.ITALIC));
        String reward = rewardText(c);
        if (!reward.isEmpty()) {
            for (String n : rewardees) reward(n, c);
            say(p -> rewardees.stream().anyMatch(n -> n.equalsIgnoreCase(p.getGameProfile().getName())), t + 1500,
                    Text.literal("Reward: " + reward).formatted(Formatting.GREEN));
        }
        effects(c, true);
        String names = String.join(", ", rewardees);
        lore.chronicle("calling", "The calling answered", targetName(tgt).substring(0, 1).toUpperCase(Locale.ROOT) + targetName(tgt).substring(1)
                + " answered \"" + str(c, "title") + "\"" + (names.isEmpty() ? "" : " (" + names + ")") + ". " + firstLine(c, "winLines"));
        followUp(c, "thenWin", tgt, t);
    }

    private void fail(JsonObject c, String why) {
        if (!str(c, "state").equals("active")) return;
        c.addProperty("state", "failed");
        c.addProperty("finished", System.currentTimeMillis());
        if (why != null) c.addProperty("why", why);
        String tgt = str(c, "target");
        Predicate<ServerPlayerEntity> who = p -> targets(tgt, p);
        long t = 0;
        say(who, t, Text.literal("✦ " + (why != null ? "The calling is broken: " : "The calling has passed: ") + str(c, "title") + " ✦").formatted(Formatting.RED, Formatting.BOLD));
        if (why != null) say(who, t += 1500, Text.literal(why + ".").formatted(Formatting.GRAY));
        for (String line : linesOf(c, "loseLines", LOSE_LINES)) say(who, t += 2500, Text.literal(line).formatted(Formatting.YELLOW, Formatting.ITALIC));
        effects(c, false);
        lore.chronicle("calling", "A calling unanswered", "\"" + str(c, "title") + "\" was not done by " + targetName(tgt)
                + (why != null ? " (" + why + ")" : "") + ". " + firstLine(c, "loseLines"));
        followUp(c, "thenLose", tgt, t);
    }

    private void effects(JsonObject c, boolean won) {
        double heart = dbl(c, won ? "heartWin" : "heartLose", 0);
        if (heart != 0) lore.storyHeart(heart);
        double feud = dbl(c, won ? "feudWin" : "feudLose", 0);
        if (feud != 0) lore.storyFeud(str(c, "feudA"), str(c, "feudB"), feud);
        if (!won && bool(c, "warOnFail")) lore.storyWar(str(c, "feudA"), str(c, "feudB"), "\"" + str(c, "title") + "\" went unanswered, and blood followed");
        if (won && bool(c, "warOnWin")) lore.storyWar(str(c, "feudA"), str(c, "feudB"), "\"" + str(c, "title") + "\" was done, and it meant war");
    }

    /** Branching: the calling written to come next after a win or a loss. Sent after the outcome lines. */
    private void followUp(JsonObject c, String field, String target, long after) {
        String next = str(c, field);
        if (next.isEmpty()) return;
        JsonObject def = poolById(next);
        if (def == null) return;
        JsonObject n = issue(def, str(def, "target").equals("same") ? target : null, false, after + 6000);
        if (n != null) n.addProperty("after", str(c, "uid"));
    }

    private void reward(String name, JsonObject c) {
        JsonObject r = new JsonObject();
        r.addProperty("item", str(c, "rewardItem"));
        r.addProperty("count", num(c, "rewardCount", 0));
        r.addProperty("xp", num(c, "rewardXp", 0));
        r.addProperty("title", str(c, "title"));
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(name);
        if (p != null) give(p, r);
        else pendingRewards.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new JsonArray()).add(r);
    }

    private static void give(ServerPlayerEntity p, JsonObject r) {
        String id = str(r, "item");
        int count = num(r, "count", 0);
        if (!id.isEmpty() && count > 0) {
            Identifier ident = Identifier.tryParse(id);
            if (ident != null && Registries.ITEM.containsId(ident)) {
                Item item = Registries.ITEM.get(ident);
                while (count > 0) {
                    int n = Math.min(count, item.getMaxCount());
                    p.getInventory().offerOrDrop(new ItemStack(item, n));
                    count -= n;
                }
            }
        }
        int xp = num(r, "xp", 0);
        if (xp > 0) p.addExperienceLevels(xp);
    }

    /** Server thread: hand out rewards earned while offline and remind them of their callings. */
    synchronized void onJoin(ServerPlayerEntity p) {
        String name = p.getGameProfile().getName();
        JsonArray owed = pendingRewards.remove(name.toLowerCase(Locale.ROOT));
        if (owed != null) {
            for (JsonElement e : owed) give(p, e.getAsJsonObject());
            say(q -> q == p, 4000, Text.literal("You received rewards from callings finished while you were away.").formatted(Formatting.GREEN));
            save();
        }
        if (chapter == null) return;
        List<JsonObject> mine = active().stream().filter(c -> targets(str(c, "target"), p)).toList();
        if (!mine.isEmpty()) say(q -> q == p, 5000, Text.literal("✦ You have " + mine.size() + " calling" + (mine.size() == 1 ? "" : "s") + " waiting. Type /calling to see.").formatted(Formatting.GOLD));
    }

    /** /calling in game. */
    synchronized List<Text> describeFor(ServerPlayerEntity p) {
        List<Text> out = new ArrayList<>();
        if (chapter == null) {
            out.add(Text.literal("No story chapter is running right now.").formatted(Formatting.GRAY));
            return out;
        }
        out.add(Text.literal("✦ " + str(chapter, "title") + " · day " + day() + " of " + chapter.get("days").getAsInt() + " ✦").formatted(Formatting.GOLD, Formatting.BOLD));
        long now = System.currentTimeMillis();
        List<JsonObject> mine = active().stream().filter(c -> targets(str(c, "target"), p)).toList();
        if (mine.isEmpty()) out.add(Text.literal("No callings for you right now. Keep an eye on chat.").formatted(Formatting.GRAY));
        for (JsonObject c : mine) {
            MutableText t = Text.literal(str(c, "title")).formatted(Formatting.YELLOW, Formatting.BOLD)
                    .append(Text.literal(" (for " + targetName(str(c, "target")) + ")").formatted(Formatting.GRAY));
            out.add(t);
            String prog = str(c, "goal").equals("peace") || str(c, "goal").equals("visit") ? "" : " · " + c.get("progress").getAsInt() + "/" + num(c, "count", 1);
            out.add(Text.literal("  ➤ " + goalText(c) + prog + " · " + left(c.get("deadline").getAsLong() - now) + " left").formatted(Formatting.WHITE));
            if (!rewardText(c).isEmpty()) out.add(Text.literal("  Reward: " + rewardText(c)).formatted(Formatting.GREEN));
        }
        return out;
    }

    /* ======================= the server writes its own callings ======================= */

    private JsonObject generate() {
        List<ServerPlayerEntity> on = server.getPlayerManager().getPlayerList();
        if (on.isEmpty()) return null;
        // peoples with someone online
        List<Lore.People> present = new ArrayList<>();
        for (ServerPlayerEntity p : on) {
            Lore.People pp = lore.peopleFor(p);
            if (pp != null && !present.contains(pp)) present.add(pp);
        }
        List<JsonObject> options = new ArrayList<>();
        // the night grows: everyone
        options.add(gen("Shadows around the Heart", "everyone", "kill", "hostile", 25 + on.size() * 5, 2,
                "Night creatures are gathering around the Heart of Everwyn.\nIts light draws them like moths.\nDrive them back, all of you, before the Heart dims.",
                "minecraft:golden_carrot", 8, 3, 3, -3, null, null, 0, 0,
                "The creatures scatter into the dark.\nThe Heart's glow steadies. You held the line together.",
                "Too many creatures, too few blades.\nThe Heart dims, and the old courts whisper that no one came."));
        for (Lore.People pp : present) {
            String[] tribute = switch (pp) {
                case VALEDORN -> new String[]{"Tribute for the Iron Crown", "minecraft:iron_ingot", "24",
                        "The Iron Crown's forges have gone cold.\nThe king asks every loyal subject for iron.\nBring it, and the Crown will remember your name."};
                case AELORIA -> new String[]{"Saplings for the poisoned groves", "minecraft:oak_sapling", "16",
                        "The groves near the old courts are dying from the poison of human mines.\nThe High Elves ask for saplings to plant them again."};
                case BRIDGEBORN -> new String[]{"Bread for the border villages", "minecraft:bread", "32",
                        "Winter is coming to the border villages.\nNeither crown will feed the Bridgeborn.\nThey must feed each other."};
                case UNDERKIN -> new String[]{"Coal for the halls under the hills", "minecraft:coal", "48",
                        "The great forges under the hills are hungry.\nThe Underkin owe nothing to either crown, and they need nothing from them.\nOnly coal."};
            };
            options.add(gen(tribute[0], "people:" + pp.name(), "item", tribute[1], Integer.parseInt(tribute[2]), 2, tribute[3],
                    "minecraft:emerald", 6, 4, 2, -2, null, null, 0, 0, null, null).deepCopy());
            options.get(options.size() - 1).addProperty("take", true);
            for (Lore.People other : Lore.People.values()) {
                if (other == pp) continue;
                double f = lore.feud(pp, other);
                if (f >= 30 && !lore.atWar()) options.add(gen("A fragile truce with " + other.plain(), "people:" + pp.name(), "peace", other.name(), 1, 2,
                        "Envoys of " + other.display + " have come with open hands.\nFor two hours, no one of " + pp.display + " may shed their blood.\nCan your people keep a promise?",
                        "minecraft:experience_bottle", 8, 0, 3, -2, pp.name(), other.name(), -15, 15,
                        "The truce held.\nFor once, " + pp.display + " and " + other.display + " remember they share one world.",
                        "So you chose your own path.\n" + other.display.substring(0, 1).toUpperCase(Locale.ROOT) + other.display.substring(1) + " will remember this betrayal."));
                if (f >= 60 && !lore.atWar()) options.add(gen("Strike at " + other.plain(), "people:" + pp.name(), "pvp", other.name(), 1, 1.5,
                        "The elders of " + pp.display + " have run out of patience.\nOne blow against " + other.display + " will show them we are not afraid.",
                        "minecraft:iron_ingot", 10, 3, -1, 0, pp.name(), other.name(), 10, -8,
                        "Blood was spilled. The feud burns hotter, and the bards are already singing.",
                        "Your people hesitated.\nPerhaps peace was meant to be, or perhaps the elders will not forgive you."));
            }
        }
        ServerPlayerEntity lucky = on.get(rnd.nextInt(on.size()));
        BlockPos spawn = server.getOverworld().getSpawnPos();
        JsonObject vision = gen("A vision at the old stones", "player:" + lucky.getGameProfile().getName(), "visit", "", 1, 1,
                "You dreamed of the place where the world began.\nThe Heart of Everwyn is calling you there, alone.",
                "minecraft:ender_pearl", 4, 5, 2, 0, null, null, 0, 0,
                "You arrive, and for a moment you hear the Heart beating beneath the stones.\nIt knows your name now.",
                "The vision fades. Whatever waited at the old stones has gone quiet.");
        vision.addProperty("x", spawn.getX());
        vision.addProperty("z", spawn.getZ());
        vision.addProperty("dim", "minecraft:overworld");
        vision.addProperty("radius", 12);
        options.add(vision);
        options.add(gen("Bones for the oracle", "player:" + lucky.getGameProfile().getName(), "kill", "minecraft:skeleton", 6, 1.5,
                "An oracle in the border villages needs bones to read the future.\nShe asked for you by name.",
                "minecraft:lapis_lazuli", 16, 3, 1, 0, null, null, 0, 0, null, null));
        return options.get(rnd.nextInt(options.size()));
    }

    private static JsonObject gen(String title, String target, String goal, String thing, int count, double hours, String story,
                                  String rewardItem, int rewardCount, int xp, double heartWin, double heartLose,
                                  String feudA, String feudB, double feudWin, double feudLose, String win, String lose) {
        JsonObject d = new JsonObject();
        d.addProperty("title", title);
        d.addProperty("target", target);
        d.addProperty("goal", goal);
        d.addProperty("thing", thing);
        d.addProperty("count", count);
        d.addProperty("hours", hours);
        d.addProperty("story", story);
        d.addProperty("rewardItem", rewardItem);
        d.addProperty("rewardCount", rewardCount);
        d.addProperty("rewardXp", xp);
        d.addProperty("heartWin", heartWin);
        d.addProperty("heartLose", heartLose);
        if (feudA != null) d.addProperty("feudA", feudA);
        if (feudB != null) d.addProperty("feudB", feudB);
        d.addProperty("feudWin", feudWin);
        d.addProperty("feudLose", feudLose);
        if (win != null) d.add("winLines", linesArray(win));
        if (lose != null) d.add("loseLines", linesArray(lose));
        return d;
    }

    /* ======================= chapters ======================= */

    synchronized String startChapter(String title, String intro, int days, int minPlayers, int perDay, boolean auto) {
        if (chapter != null) throw new IllegalArgumentException("A chapter is already running. End it first.");
        title = clean(title, 80, "Give the chapter a title");
        intro = intro == null ? "" : intro.trim();
        if (intro.length() > 3000) throw new IllegalArgumentException("Keep the story intro under 3000 letters");
        long now = System.currentTimeMillis();
        chapter = new JsonObject();
        chapter.addProperty("title", title);
        chapter.addProperty("intro", intro);
        chapter.addProperty("start", now);
        chapter.addProperty("days", clamp(days, 1, 60));
        chapter.addProperty("end", now + clamp(days, 1, 60) * DAY);
        settings(minPlayers, perDay, auto);
        chapter.addProperty("today", LocalDate.now().toString());
        chapter.addProperty("issuedToday", 0);
        chapter.addProperty("lastIssue", 0L);
        chapter.addProperty("heartStart", lore.heartNow());
        JsonObject fs = new JsonObject();
        lore.feudsNow().forEach(fs::addProperty);
        chapter.add("feudsStart", fs);
        chapter.add("callings", new JsonArray());
        JsonObject stats = new JsonObject();
        stats.add("pvp", new JsonObject());
        stats.add("killers", new JsonObject());
        chapter.add("stats", stats);
        // tell everyone the story so far
        Predicate<ServerPlayerEntity> all = p -> true;
        title(all, 0, Text.literal(title).formatted(Formatting.GOLD), Text.literal("A new chapter begins").formatted(Formatting.YELLOW));
        say(all, 0, Text.literal("✦ A new chapter begins: " + title + " ✦").formatted(Formatting.GOLD, Formatting.BOLD));
        long t = 0;
        for (String line : intro.split("\\n")) if (!line.isBlank()) say(all, t += 3000, Text.literal(line.trim()).formatted(Formatting.YELLOW, Formatting.ITALIC));
        lore.chronicleQuiet("chapter", "A new chapter: " + title, intro.isEmpty() ? "A new chapter of the story of Everwyn begins." : intro.replace("\n", " "));
        save();
        return "Chapter started. Callings begin once " + chapter.get("minPlayers").getAsInt() + " players are on.";
    }

    synchronized String editChapter(String title, String intro, Integer days, Integer minPlayers, Integer perDay, Boolean auto) {
        if (chapter == null) throw new IllegalArgumentException("No chapter is running");
        if (title != null) chapter.addProperty("title", clean(title, 80, "Give the chapter a title"));
        if (intro != null) {
            if (intro.length() > 3000) throw new IllegalArgumentException("Keep the story intro under 3000 letters");
            chapter.addProperty("intro", intro.trim());
        }
        if (days != null) {
            chapter.addProperty("days", clamp(days, 1, 60));
            chapter.addProperty("end", chapter.get("start").getAsLong() + clamp(days, 1, 60) * DAY);
        }
        settings(minPlayers == null ? chapter.get("minPlayers").getAsInt() : minPlayers,
                perDay == null ? chapter.get("perDay").getAsInt() : perDay,
                auto == null ? chapter.get("auto").getAsBoolean() : auto);
        save();
        return "Chapter saved";
    }

    private void settings(int minPlayers, int perDay, boolean auto) {
        chapter.addProperty("minPlayers", clamp(minPlayers, 1, 50));
        chapter.addProperty("perDay", clamp(perDay, 0, 12));
        chapter.addProperty("auto", auto);
    }

    synchronized String endChapter(String why) {
        if (chapter == null) throw new IllegalArgumentException("No chapter is running");
        long now = System.currentTimeMillis();
        for (JsonObject c : active()) {
            c.addProperty("state", "ended");
            c.addProperty("finished", now);
        }
        chapter.addProperty("ended", now);
        String summary = summary();
        JsonObject a = new JsonObject();
        a.addProperty("title", str(chapter, "title"));
        a.addProperty("start", chapter.get("start").getAsLong());
        a.addProperty("end", now);
        a.addProperty("summary", summary);
        archive.add(0, a);
        while (archive.size() > 12) archive.remove(archive.size() - 1);
        String title = str(chapter, "title");
        chapter = null;
        lore.chronicle("chapter", "The chapter closes", "\"" + title + "\" has come to an end. What happens next is not yet written.");
        Notifier.send("server", "Chapter finished: " + title, why + ". The summary is ready in the app (Lore tab) so you can write the next chapter.", "scroll");
        events.add("event", null, "Chapter finished: " + title + " (summary in the Lore tab)");
        save();
        return "Chapter ended. The summary is in the Lore tab.";
    }

    /* ======================= the summary ======================= */

    private String summary() {
        StringBuilder b = new StringBuilder();
        long start = chapter.get("start").getAsLong(), end = chapter.get("ended").getAsLong();
        List<JsonObject> all = new ArrayList<>();
        chapter.getAsJsonArray("callings").forEach(e -> all.add(e.getAsJsonObject()));
        long done = all.stream().filter(c -> str(c, "state").equals("done")).count();
        long failed = all.stream().filter(c -> str(c, "state").equals("failed")).count();
        b.append("CHAPTER SUMMARY: ").append(str(chapter, "title")).append('\n');
        b.append(DATE.format(Instant.ofEpochMilli(start))).append(" to ").append(DATE.format(Instant.ofEpochMilli(end)))
                .append(" (").append(plural(Math.max(1, Math.round((end - start) / (double) DAY)), "day")).append(")\n\n");
        if (!str(chapter, "intro").isEmpty()) b.append("THE STORY YOU WROTE\n").append(str(chapter, "intro")).append("\n\n");

        b.append("CALLINGS: ").append(all.size()).append(" sent, ").append(done).append(" answered, ").append(failed).append(" failed\n");
        for (JsonObject c : all) {
            String st = switch (str(c, "state")) {
                case "done" -> "ANSWERED" + (c.has("doneBy") && c.getAsJsonArray("doneBy").size() > 0 ? " by " + join(c.getAsJsonArray("doneBy")) : "");
                case "failed" -> "FAILED" + (c.has("why") ? " (" + str(c, "why") + ")" : "");
                default -> "UNFINISHED when the chapter ended";
            };
            b.append("- Day ").append(num(c, "day", 1)).append(", \"").append(str(c, "title")).append("\" for ").append(targetName(str(c, "target")))
                    .append(bool(c, "generated") ? " [written by the server]" : "").append(c.has("after") ? " [follow-up]" : "").append('\n');
            b.append("    ").append(goalText(c));
            if (!str(c, "goal").equals("peace") && !str(c, "goal").equals("visit")) b.append(" (got ").append(c.get("progress").getAsInt()).append('/').append(num(c, "count", 1)).append(')');
            b.append(" -> ").append(st).append('\n');
            JsonObject h = c.getAsJsonObject("helpers");
            if (h != null && h.size() > 1) {
                b.append("    Helped: ");
                h.entrySet().forEach(e -> b.append(e.getKey()).append(" ").append(e.getValue().getAsInt()).append(", "));
                b.setLength(b.length() - 2);
                b.append('\n');
            }
        }
        b.append('\n');

        Map<String, Integer> answered = new LinkedHashMap<>();
        for (JsonObject c : all) if (str(c, "state").equals("done") && c.has("doneBy")) for (JsonElement e : c.getAsJsonArray("doneBy")) answered.merge(e.getAsString(), 1, Integer::sum);
        if (!answered.isEmpty()) {
            b.append("WHO ANSWERED THE MOST\n");
            answered.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(10)
                    .forEach(e -> b.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append(" calling").append(e.getValue() == 1 ? "" : "s").append('\n'));
            b.append('\n');
        }

        b.append("THE PEOPLES\n");
        for (Lore.People p : Lore.People.values()) {
            long pd = all.stream().filter(c -> str(c, "target").equals("people:" + p.name()) && str(c, "state").equals("done")).count();
            long pf = all.stream().filter(c -> str(c, "target").equals("people:" + p.name()) && str(c, "state").equals("failed")).count();
            b.append("- ").append(p.plain()).append(": ").append(plural(pd, "calling")).append(" answered, ").append(pf).append(" failed\n");
        }
        JsonObject stats = chapter.getAsJsonObject("stats");
        JsonObject pvp = stats.getAsJsonObject("pvp");
        if (pvp.size() > 0) {
            b.append("\nPLAYER KILLS (killer's people > victim's people)\n");
            pvp.entrySet().stream().sorted((x, y) -> y.getValue().getAsInt() - x.getValue().getAsInt())
                    .forEach(e -> {
                        String[] kv = e.getKey().split(">");
                        b.append("- ").append(peopleWord(kv[0])).append(" killed ").append(peopleWord(kv.length > 1 ? kv[1] : "")).append(": ").append(e.getValue().getAsInt()).append('\n');
                    });
            JsonObject killers = stats.getAsJsonObject("killers");
            b.append("Deadliest: ");
            killers.entrySet().stream().sorted((x, y) -> y.getValue().getAsInt() - x.getValue().getAsInt()).limit(5)
                    .forEach(e -> b.append(e.getKey()).append(" (").append(e.getValue().getAsInt()).append(") "));
            b.append('\n');
        }

        double h0 = chapter.get("heartStart").getAsDouble(), h1 = lore.heartNow();
        b.append("\nTHE HEART OF EVERWYN: ").append(Math.round(h0)).append("% -> ").append(Math.round(h1)).append("%\n");
        b.append("\nFEUDS (start -> end)\n");
        Map<String, Double> f1 = lore.feudsNow();
        JsonObject f0 = chapter.getAsJsonObject("feudsStart");
        Lore.People[] ps = Lore.People.values();
        String hottest = null;
        double hot = -1;
        for (int i = 0; i < ps.length; i++) for (int j = i + 1; j < ps.length; j++) {
            String k = ps[i].name() + "|" + ps[j].name();
            double a = f0.has(k) ? f0.get(k).getAsDouble() : 0, z = f1.getOrDefault(k, 0.0);
            b.append("- ").append(ps[i].plain()).append(" & ").append(ps[j].plain()).append(": ").append(Math.round(a)).append(" -> ").append(Math.round(z))
                    .append(z >= 60 ? " (hostile)" : z >= 30 ? " (tense)" : " (calm)").append('\n');
            if (z > hot) { hot = z; hottest = ps[i].plain() + " and " + ps[j].plain(); }
        }

        List<JsonObject> chron = lore.chronicleSince(start);
        List<JsonObject> wars = chron.stream().filter(e -> str(e, "kind").equals("war") && (str(e, "title").startsWith("Victory") || str(e, "title").equals("The war ends") || str(e, "title").equals("Border War!"))).toList();
        if (!wars.isEmpty()) {
            b.append("\nWARS\n");
            wars.forEach(e -> b.append("- ").append(DATE.format(Instant.ofEpochMilli(e.get("time").getAsLong()))).append(": ").append(str(e, "text")).append('\n'));
        }

        b.append("\nTHREADS TO PICK UP NEXT CHAPTER\n");
        for (JsonObject c : all) if (str(c, "state").equals("failed"))
            b.append("- ").append(capital(targetName(str(c, "target")))).append(" did not answer \"").append(str(c, "title")).append("\". What does that cost them?\n");
        if (hottest != null && hot >= 30) b.append("- The worst feud is between ").append(hottest).append(" (").append(Math.round(hot)).append("/100).").append(hot >= 60 ? " War is close." : "").append('\n');
        if (!answered.isEmpty()) {
            String hero = answered.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
            b.append("- ").append(hero).append(" answered the most callings. A hero, a leader, or a target?\n");
        }
        if (h1 < 40) b.append("- The Heart of Everwyn is weak (").append(Math.round(h1)).append("%). Something must be done to save it.\n");
        else if (h1 >= 80) b.append("- The Heart of Everwyn is strong (").append(Math.round(h1)).append("%). A time of peace... or the calm before something worse.\n");

        b.append("\nFULL CHRONICLE OF THIS CHAPTER\n");
        for (JsonObject e : chron) b.append("- ").append(DATE_TIME.format(Instant.ofEpochMilli(e.get("time").getAsLong()))).append(" | ")
                .append(str(e, "title")).append(": ").append(str(e, "text")).append('\n');
        return b.toString();
    }

    /* ======================= the owner's callings ======================= */

    synchronized String saveCalling(JsonObject in) {
        JsonObject d = new JsonObject();
        String id = str(in, "id");
        JsonObject old = id.isEmpty() ? null : poolById(id);
        if (!id.isEmpty() && old == null) throw new IllegalArgumentException("That calling no longer exists");
        d.addProperty("id", old != null ? id : "C" + (nextId++));
        d.addProperty("title", clean(str(in, "title"), 80, "Give the calling a title"));
        String story = str(in, "story").trim();
        if (story.length() > 1500) throw new IllegalArgumentException("Keep the story under 1500 letters");
        d.addProperty("story", story);
        String target = str(in, "target").trim();
        if (!(target.equals("everyone") || target.equals("random") || target.equals("same")
                || (target.startsWith("people:") && Lore.parse(target.substring(7)) != null)
                || (target.startsWith("player:") && target.length() > 7)))
            throw new IllegalArgumentException("Pick who gets the calling");
        if (target.startsWith("people:")) target = "people:" + Lore.parse(target.substring(7)).name();
        d.addProperty("target", target);
        String goal = str(in, "goal");
        if (!GOALS.contains(goal)) throw new IllegalArgumentException("Pick what they have to do");
        d.addProperty("goal", goal);
        String thing = str(in, "thing").trim().toLowerCase(Locale.ROOT);
        switch (goal) {
            case "item" -> thing = checkId(thing, "item");
            case "mine" -> thing = checkId(thing, "block");
            case "kill" -> thing = thing.isEmpty() || thing.equals("hostile") || thing.equals("any monster") ? "hostile" : checkId(thing, "mob");
            case "pvp", "peace" -> {
                Lore.People p = Lore.parse(thing);
                if (!thing.isEmpty() && p == null) throw new IllegalArgumentException("Pick a people, or leave it empty for anyone");
                thing = p == null ? "" : p.name();
            }
            default -> thing = "";
        }
        d.addProperty("thing", thing);
        d.addProperty("count", clamp(num(in, "count", 1), 1, 10000));
        d.addProperty("take", goal.equals("item") && bool(in, "take"));
        if (goal.equals("visit")) {
            d.addProperty("x", (int) dbl(in, "x", 0));
            d.addProperty("z", (int) dbl(in, "z", 0));
            d.addProperty("radius", clamp(num(in, "radius", 10), 2, 500));
            String dim = str(in, "dim").trim();
            d.addProperty("dim", dim.isEmpty() ? "minecraft:overworld" : dim.contains(":") ? dim : "minecraft:" + dim);
        }
        double hours = dbl(in, "hours", 2);
        if (!(hours >= 0.1 && hours <= 168)) throw new IllegalArgumentException("Time limit must be between 0.1 and 168 hours");
        d.addProperty("hours", hours);
        String reward = str(in, "rewardItem").trim().toLowerCase(Locale.ROOT);
        d.addProperty("rewardItem", reward.isEmpty() ? "" : checkId(reward, "item"));
        d.addProperty("rewardCount", clamp(num(in, "rewardCount", 0), 0, 2304));
        d.addProperty("rewardXp", clamp(num(in, "rewardXp", 0), 0, 100));
        d.add("winLines", lines(str(in, "winLines")));
        d.add("loseLines", lines(str(in, "loseLines")));
        for (String k : new String[]{"heartWin", "heartLose", "feudWin", "feudLose"}) d.addProperty(k, Math.max(-50, Math.min(50, dbl(in, k, 0))));
        Lore.People fa = Lore.parse(str(in, "feudA")), fb = Lore.parse(str(in, "feudB"));
        if ((dbl(d, "feudWin", 0) != 0 || dbl(d, "feudLose", 0) != 0 || bool(in, "warOnFail") || bool(in, "warOnWin")) && (fa == null || fb == null || fa == fb))
            throw new IllegalArgumentException("Pick the two peoples whose feud changes");
        if (fa != null) d.addProperty("feudA", fa.name());
        if (fb != null) d.addProperty("feudB", fb.name());
        d.addProperty("warOnFail", bool(in, "warOnFail"));
        d.addProperty("warOnWin", bool(in, "warOnWin"));
        d.addProperty("fromDay", clamp(num(in, "fromDay", 1), 1, 60));
        d.addProperty("followUpOnly", bool(in, "followUpOnly"));
        for (String k : new String[]{"thenWin", "thenLose"}) {
            String n = str(in, k);
            if (!n.isEmpty() && poolById(n) == null) throw new IllegalArgumentException("The follow-up calling no longer exists");
            if (n.equals(d.get("id").getAsString())) throw new IllegalArgumentException("A calling can't follow itself");
            d.addProperty(k, n);
        }
        if (old != null) {
            if (old.has("usedAt")) d.add("usedAt", old.get("usedAt"));
            pool.set(pool.indexOf(old), d);
        } else pool.add(d);
        save();
        return old != null ? "Calling saved" : "Calling added";
    }

    synchronized String deleteCalling(String id) {
        JsonObject d = poolById(id);
        if (d == null) throw new IllegalArgumentException("That calling no longer exists");
        pool.remove(d);
        for (JsonObject o : pool) for (String k : new String[]{"thenWin", "thenLose"}) if (str(o, k).equals(id)) o.addProperty(k, "");
        save();
        return "Calling deleted";
    }

    synchronized String moveCalling(String id, int by) {
        JsonObject d = poolById(id);
        if (d == null) throw new IllegalArgumentException("That calling no longer exists");
        int i = pool.indexOf(d), j = Math.max(0, Math.min(pool.size() - 1, i + by));
        pool.remove(i);
        pool.add(j, d);
        save();
        return "Moved";
    }

    synchronized String clearUsed() {
        long start = chapter == null ? Long.MAX_VALUE : chapter.get("start").getAsLong();
        int before = pool.size();
        pool.removeIf(d -> d.has("usedAt") && d.get("usedAt").getAsLong() < start);
        save();
        return "Removed " + (before - pool.size()) + " old callings";
    }

    /** The owner sends a calling right now (any number of players online). */
    synchronized String sendNow(String id, String target) {
        if (chapter == null) throw new IllegalArgumentException("Start a chapter first");
        JsonObject d = poolById(id);
        if (d == null) throw new IllegalArgumentException("That calling no longer exists");
        String t = target == null || target.isBlank() ? null : target.trim();
        if (str(d, "target").equals("same") && t == null) t = "everyone";
        if (t != null && t.startsWith("people:") && Lore.parse(t.substring(7)) == null) throw new IllegalArgumentException("Unknown people");
        JsonObject c = issue(d, t, false, 0);
        if (c == null) throw new IllegalArgumentException("Nobody who can take that calling is online");
        save();
        return "Sent to " + targetName(str(c, "target"));
    }

    /** The owner cancels a live calling (no reward, no lore change). */
    synchronized String cancel(String uid) {
        if (chapter == null) throw new IllegalArgumentException("No chapter is running");
        for (JsonObject c : active()) if (str(c, "uid").equals(uid)) {
            c.addProperty("state", "ended");
            c.addProperty("finished", System.currentTimeMillis());
            c.addProperty("why", "cancelled by staff");
            save();
            return "Calling cancelled";
        }
        throw new IllegalArgumentException("That calling isn't active");
    }

    /* ======================= app ======================= */

    synchronized JsonObject json(boolean admin) {
        JsonObject o = new JsonObject();
        if (chapter != null) {
            JsonObject ch = new JsonObject();
            for (String k : new String[]{"title", "intro", "start", "end", "days", "minPlayers", "perDay", "auto", "issuedToday"}) if (chapter.has(k)) ch.add(k, chapter.get(k));
            ch.addProperty("day", day());
            ch.addProperty("online", server.getCurrentPlayerCount());
            JsonArray cs = new JsonArray();
            chapter.getAsJsonArray("callings").forEach(e -> cs.add(e.deepCopy()));
            ch.add("callings", cs);
            o.add("chapter", ch);
        }
        if (admin) {
            JsonArray p = new JsonArray();
            long start = chapter == null ? Long.MAX_VALUE : chapter.get("start").getAsLong();
            for (JsonObject d : pool) {
                JsonObject c = d.deepCopy();
                c.addProperty("used", d.has("usedAt") && d.get("usedAt").getAsLong() >= start);
                c.addProperty("goalText", goalText(d));
                p.add(c);
            }
            o.add("pool", p);
            JsonArray a = new JsonArray();
            archive.forEach(x -> a.add(x.deepCopy()));
            o.add("archive", a);
        }
        return o;
    }

    /* ======================= helpers ======================= */

    private List<JsonObject> active() {
        List<JsonObject> out = new ArrayList<>();
        if (chapter == null) return out;
        for (JsonElement e : chapter.getAsJsonArray("callings")) if (str(e.getAsJsonObject(), "state").equals("active")) out.add(e.getAsJsonObject());
        return out;
    }

    private List<String> onlineMatching(JsonObject c) {
        List<String> out = new ArrayList<>();
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) if (targets(str(c, "target"), p)) out.add(p.getGameProfile().getName());
        return out;
    }

    private boolean targets(String target, ServerPlayerEntity p) {
        if (target.equals("everyone")) return true;
        if (target.startsWith("player:")) return target.substring(7).equalsIgnoreCase(p.getGameProfile().getName());
        if (target.startsWith("people:")) {
            Lore.People pp = lore.peopleFor(p);
            return pp != null && pp.name().equals(target.substring(7));
        }
        return false;
    }

    static String targetName(String target) {
        if (target.equals("everyone")) return "everyone";
        if (target.equals("random")) return "one random player";
        if (target.equals("same")) return "the same players";
        if (target.startsWith("player:")) return target.substring(7);
        if (target.startsWith("people:")) {
            Lore.People p = Lore.parse(target.substring(7));
            return p == null ? target : p.display;
        }
        return target;
    }

    static String goalText(JsonObject c) {
        int n = num(c, "count", 1);
        String thing = str(c, "thing");
        return switch (str(c, "goal")) {
            case "item" -> (bool(c, "take") ? "Bring " : "Have ") + n + " " + nice(thing) + (bool(c, "take") ? " (they will be taken)" : " in your inventory");
            case "kill" -> "Kill " + n + " " + (thing.equals("hostile") ? "hostile mobs" : nice(thing));
            case "pvp" -> "Kill " + n + " player" + (n == 1 ? "" : "s") + (thing.isEmpty() ? "" : " of " + Lore.parse(thing).plain());
            case "mine" -> "Mine " + n + " " + nice(thing);
            case "visit" -> "Go to " + (int) dbl(c, "x", 0) + ", " + (int) dbl(c, "z", 0)
                    + (str(c, "dim").isEmpty() || str(c, "dim").endsWith("overworld") ? "" : " in the " + LedgerBridge.dimShort(str(c, "dim")));
            case "peace" -> "Don't kill any player" + (thing.isEmpty() ? "" : " of " + Lore.parse(thing).plain()) + " until time runs out";
            default -> "?";
        };
    }

    static String rewardText(JsonObject c) {
        List<String> parts = new ArrayList<>();
        if (!str(c, "rewardItem").isEmpty() && num(c, "rewardCount", 0) > 0) parts.add(num(c, "rewardCount", 0) + " " + nice(str(c, "rewardItem")));
        if (num(c, "rewardXp", 0) > 0) parts.add(num(c, "rewardXp", 0) + " XP levels");
        return String.join(" + ", parts);
    }

    private static String nice(String id) {
        String p = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        p = p.replace('_', ' ');
        return p.isEmpty() ? p : Character.toUpperCase(p.charAt(0)) + p.substring(1);
    }

    private static String checkId(String id, String what) {
        if (id.isEmpty()) throw new IllegalArgumentException("Enter the " + what + " id, like minecraft:" + (what.equals("item") ? "iron_ingot" : what.equals("block") ? "diamond_ore" : "zombie"));
        if (!id.contains(":")) id = "minecraft:" + id.replace(' ', '_');
        Identifier ident = Identifier.tryParse(id);
        boolean ok = ident != null && switch (what) {
            case "item" -> Registries.ITEM.containsId(ident);
            case "block" -> Registries.BLOCK.containsId(ident);
            default -> Registries.ENTITY_TYPE.containsId(ident);
        };
        if (!ok) throw new IllegalArgumentException("This server has no " + what + " called " + id);
        return id;
    }

    private void remind(JsonObject c) {
        long left = c.get("deadline").getAsLong() - System.currentTimeMillis();
        String prog = str(c, "goal").equals("peace") || str(c, "goal").equals("visit") ? "" : " (" + c.get("progress").getAsInt() + "/" + num(c, "count", 1) + ")";
        say(p -> targets(str(c, "target"), p), 0, Text.literal("⌛ " + str(c, "title") + ": " + left(left) + " left" + prog + ". " + goalText(c) + ".").formatted(Formatting.GOLD));
    }

    private void say(Predicate<ServerPlayerEntity> who, long delay, Text text) {
        lines.add(new Line(System.currentTimeMillis() + delay, lineSeq++, who, text, null));
    }

    /** A big title in the middle of the screen. */
    private void title(Predicate<ServerPlayerEntity> who, long delay, Text title, Text subtitle) {
        lines.add(new Line(System.currentTimeMillis() + delay, lineSeq++, who, title, subtitle));
    }

    private void deliver(Line l) {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            try {
                if (!l.who.test(p)) continue;
                if (l.subtitle != null) {
                    p.networkHandler.sendPacket(new TitleFadeS2CPacket(10, 70, 20));
                    p.networkHandler.sendPacket(new SubtitleS2CPacket(l.subtitle));
                    p.networkHandler.sendPacket(new TitleS2CPacket(l.text));
                } else p.sendMessage(l.text, false);
            } catch (Exception e) {
                EverwynWatch.LOG.debug("Story message failed", e);
            }
        }
    }

    private int day() {
        return chapter == null ? 0 : (int) ((System.currentTimeMillis() - chapter.get("start").getAsLong()) / DAY) + 1;
    }

    private JsonObject poolById(String id) {
        for (JsonObject d : pool) if (str(d, "id").equals(id)) return d;
        return null;
    }

    private static List<String> linesOf(JsonObject c, String key, String[] fallback) {
        List<String> out = new ArrayList<>();
        if (c.has(key) && c.get(key).isJsonArray()) for (JsonElement e : c.getAsJsonArray(key)) if (!e.getAsString().isBlank()) out.add(e.getAsString());
        if (out.isEmpty()) out.add(fallback[new Random().nextInt(fallback.length)]);
        return out;
    }

    private static String firstLine(JsonObject c, String key) {
        if (c.has(key) && c.get(key).isJsonArray() && c.getAsJsonArray(key).size() > 0) return c.getAsJsonArray(key).get(0).getAsString();
        return "";
    }

    private static JsonArray lines(String text) {
        JsonArray a = new JsonArray();
        for (String l : text.split("\\n")) {
            String s = l.trim();
            if (s.isEmpty()) continue;
            if (s.length() > 300) throw new IllegalArgumentException("Keep each line under 300 letters");
            if (a.size() >= 20) throw new IllegalArgumentException("Up to 20 lines each");
            a.add(s);
        }
        return a;
    }

    private static JsonArray linesArray(String text) {
        JsonArray a = new JsonArray();
        for (String l : text.split("\\n")) a.add(l);
        return a;
    }

    private static String left(long ms) {
        long m = Math.max(0, ms) / 60_000L;
        if (m < 60) return m + " min";
        long h = m / 60, mm = m % 60;
        if (h < 48) return h + "h" + (mm > 0 ? " " + mm + "m" : "");
        return (h / 24) + " days";
    }

    private static String plural(long n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    private static String peopleWord(String key) {
        Lore.People p = Lore.parse(key);
        return p == null ? "players with no origin" : p.plain();
    }

    private static String join(JsonArray a) {
        List<String> s = new ArrayList<>();
        a.forEach(e -> s.add(e.getAsString()));
        return String.join(", ", s);
    }

    private static String capital(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String clean(String s, int max, String missing) {
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) throw new IllegalArgumentException(missing);
        if (s.length() > max) throw new IllegalArgumentException("Keep it under " + max + " letters");
        return s;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static String str(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }

    static int num(JsonObject o, String k, int def) {
        try {
            return o.has(k) && !o.get(k).isJsonNull() && !o.get(k).getAsString().isBlank() ? (int) Math.round(Double.parseDouble(o.get(k).getAsString())) : def;
        } catch (Exception e) {
            return def;
        }
    }

    static double dbl(JsonObject o, String k, double def) {
        try {
            if (!o.has(k) || o.get(k).isJsonNull() || o.get(k).getAsString().isBlank()) return def;
            double d = Double.parseDouble(o.get(k).getAsString());
            return Double.isFinite(d) ? d : def;
        } catch (Exception e) {
            return def;
        }
    }

    static boolean bool(JsonObject o, String k) {
        if (!o.has(k) || o.get(k).isJsonNull()) return false;
        String v = o.get(k).getAsString();
        return v.equals("true") || v.equals("1") || v.equals("yes");
    }

    /* ======================= file ======================= */

    private void load() {
        if (!Files.exists(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            nextId = o.has("nextId") ? o.get("nextId").getAsInt() : 1;
            if (o.has("pool")) o.getAsJsonArray("pool").forEach(e -> pool.add(e.getAsJsonObject()));
            if (o.has("chapter") && o.get("chapter").isJsonObject()) chapter = o.getAsJsonObject("chapter");
            if (o.has("archive")) o.getAsJsonArray("archive").forEach(e -> archive.add(e.getAsJsonObject()));
            if (o.has("pendingRewards")) o.getAsJsonObject("pendingRewards").entrySet().forEach(e -> pendingRewards.put(e.getKey(), e.getValue().getAsJsonArray()));
        } catch (Exception e) {
            // keep the broken file for the owner instead of overwriting it
            try {
                Files.copy(file, file.resolveSibling(file.getFileName() + ".broken-" + System.currentTimeMillis()), StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
            }
            EverwynWatch.LOG.warn("Couldn't read {} (a copy was kept)", file, e);
        }
    }

    synchronized void save() {
        JsonObject o = new JsonObject();
        o.addProperty("nextId", nextId);
        JsonArray p = new JsonArray();
        pool.forEach(d -> p.add(d.deepCopy()));
        o.add("pool", p);
        if (chapter != null) o.add("chapter", chapter.deepCopy());
        JsonArray a = new JsonArray();
        archive.forEach(x -> a.add(x.deepCopy()));
        o.add("archive", a);
        JsonObject pr = new JsonObject();
        pendingRewards.forEach((k, v) -> pr.add(k, v.deepCopy()));
        o.add("pendingRewards", pr);
        String text = GSON.toJson(o);
        io.execute(() -> {
            try {
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, text, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                EverwynWatch.LOG.warn("Couldn't save {}", file, e);
            }
        });
    }

    void stop() {
        save();
        io.shutdown();
        try {
            io.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
