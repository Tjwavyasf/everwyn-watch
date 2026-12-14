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
    static final Set<String> GOALS = Set.of("item", "kill", "pvp", "mine", "visit", "peace", "story", "staff");

    /** Goals with a number to reach (the others are just done or not). */
    static boolean counted(String goal) {
        return !(goal.equals("peace") || goal.equals("visit") || goal.equals("story") || goal.equals("staff"));
    }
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
    private final Map<String, Integer> answered = new LinkedHashMap<>(); // player name -> callings finished, all chapters (for the leaderboard)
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
        say(who, t, Text.literal(RULE).formatted(Formatting.GOLD));
        say(who, t, Text.literal("A CALLING  ").formatted(Formatting.YELLOW).append(Text.literal(str(c, "title")).formatted(Formatting.GOLD, Formatting.BOLD))
                .append(Text.literal("  · for " + targetName(tgt)).formatted(Formatting.GRAY)));
        t = narrate(who, t + 1500, str(c, "story"), Formatting.WHITE);
        t += 2000;
        if (str(c, "goal").equals("story")) {
            // Nothing to do: the story is told, any reward goes to whoever heard it, and the story moves on.
            List<String> heard = onlineMatching(c);
            c.addProperty("state", "done");
            c.addProperty("finished", now);
            JsonArray by = new JsonArray();
            heard.forEach(by::add);
            c.add("doneBy", by);
            credit(heard);
            String reward = rewardText(c);
            if (!reward.isEmpty()) {
                for (String n : heard) reward(n, c);
                say(who, t, Text.literal("  Reward: " + reward).formatted(Formatting.GREEN));
            }
            say(who, t, Text.literal(RULE).formatted(Formatting.GOLD));
            effects(c, true);
            events.add("event", null, "Story told to " + targetName(target) + ": " + str(c, "title"));
            followUp(c, "thenWin", target, t);
            return c;
        }
        say(who, t, Text.literal("➤ " + goalText(c) + " · " + left(c.get("deadline").getAsLong() - now) + " to do it").formatted(Formatting.WHITE)
                .append(Text.literal(rewardText(c).isEmpty() ? "" : " · Reward: " + rewardText(c)).formatted(Formatting.GREEN))
                .append(Text.literal("  (type /calling to check)").formatted(Formatting.GRAY)));
        say(who, t, Text.literal(RULE).formatted(Formatting.GOLD));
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

    private static final String RULE = "━━━━━━━━━━━━  ✦  ━━━━━━━━━━━━";
    /** Default lines when the owner didn't write any; one set is picked, each line shown on its own. */
    private static final String[][] WIN_LINES = {
            {"It is done.", "Somewhere far away, the Heart of Everwyn beat once, a little stronger, as if it had noticed."},
            {"The task is finished, and the story bends the way it was meant to.", "Tonight the Chronicle writes your name in gold ink."},
            {"You answered when you were called.", "Not everyone does. Not everyone ever will. Remember that, when the next call comes."},
            {"The deed is done, and the world is a little different for it.", "Somewhere a door that was closing has stopped, and swung slowly open again."}};
    private static final String[][] LOSE_LINES = {
            {"So... you chose your own path.", "The story will remember that, too."},
            {"That wasn't supposed to happen this way.", "Somewhere a thread of fate frays and snaps, and the tale goes on without it."},
            {"The moment has passed.", "What might have been will never be known now. What comes instead is already on its way."},
            {"No one came.", "The silence where an answer should have been is louder than any war horn."}};

    /** Tells a block of story text line by line, a few seconds apart, like a narrator. Returns when it finishes. */
    private long narrate(Predicate<ServerPlayerEntity> who, long t, String text, Formatting color) {
        boolean first = true;
        for (String line : text.split("\\n")) {
            if (line.isBlank()) continue;
            if (!first) t += Math.max(2200, Math.min(5000, line.trim().length() * 45L)); // longer lines get more reading time
            first = false;
            say(who, t, Text.literal("  " + line.trim()).formatted(color, Formatting.ITALIC));
        }
        return t;
    }

    private static String names(List<String> n) {
        if (n.isEmpty()) return "";
        if (n.size() == 1) return n.get(0);
        return String.join(", ", n.subList(0, n.size() - 1)) + " and " + n.get(n.size() - 1);
    }

    private void succeed(JsonObject c, List<String> rewardees) {
        if (!str(c, "state").equals("active")) return;
        c.addProperty("state", "done");
        c.addProperty("finished", System.currentTimeMillis());
        JsonArray by = new JsonArray();
        rewardees.forEach(by::add);
        c.add("doneBy", by);
        credit(rewardees);
        String tgt = str(c, "target");
        Predicate<ServerPlayerEntity> who = p -> targets(tgt, p) || rewardees.stream().anyMatch(n -> n.equalsIgnoreCase(p.getGameProfile().getName()));
        long t = 0;
        say(who, t, Text.literal(RULE).formatted(Formatting.GREEN));
        say(who, t, Text.literal("THE CALLING IS ANSWERED  ").formatted(Formatting.GREEN).append(Text.literal(str(c, "title")).formatted(Formatting.GOLD, Formatting.BOLD)));
        t = narrate(who, t + 2000, String.join("\n", linesOf(c, "winLines", WIN_LINES)), Formatting.YELLOW);
        String reward = rewardText(c);
        if (!reward.isEmpty()) {
            for (String n : rewardees) reward(n, c);
            say(p -> rewardees.stream().anyMatch(n -> n.equalsIgnoreCase(p.getGameProfile().getName())), t + 1500,
                    Text.literal("  Reward: " + reward).formatted(Formatting.GREEN));
        }
        say(who, t + 1600, Text.literal(RULE).formatted(Formatting.GREEN));
        effects(c, true);
        String byNames = names(rewardees);
        lore.chronicle("calling", "\"" + str(c, "title") + "\" answered", pick(
                "A calling came to " + targetName(tgt) + ": \"" + str(c, "title") + "\". " + (byNames.isEmpty() ? "It was answered" : "It was answered by " + byNames) + ". " + firstLine(c, "winLines"),
                "When the call went out to " + targetName(tgt) + ", " + (byNames.isEmpty() ? "someone" : byNames) + " rose to meet it, and \"" + str(c, "title") + "\" was done. " + firstLine(c, "winLines")));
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
        say(who, t, Text.literal(RULE).formatted(Formatting.RED));
        say(who, t, Text.literal(why != null ? "THE CALLING IS BROKEN  " : "THE CALLING HAS PASSED  ").formatted(Formatting.RED).append(Text.literal(str(c, "title")).formatted(Formatting.GOLD, Formatting.BOLD)));
        if (why != null) say(who, t += 1500, Text.literal("  " + why + ".").formatted(Formatting.GRAY));
        t = narrate(who, t + 2000, String.join("\n", linesOf(c, "loseLines", LOSE_LINES)), Formatting.YELLOW);
        say(who, t + 1600, Text.literal(RULE).formatted(Formatting.RED));
        effects(c, false);
        lore.chronicle("calling", "\"" + str(c, "title") + "\" unanswered", pick(
                "A calling came to " + targetName(tgt) + ": \"" + str(c, "title") + "\". " + (why != null ? "It was broken when " + why + ". " : "No one answered in time. ") + firstLine(c, "loseLines"),
                "\"" + str(c, "title") + "\" went unanswered by " + targetName(tgt) + (why != null ? " (" + why + ")" : "") + ", and the story turned down a darker road. " + firstLine(c, "loseLines")));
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
            String prog = !counted(str(c, "goal")) ? "" : " · " + c.get("progress").getAsInt() + "/" + num(c, "count", 1);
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
        double heart = lore.heartNow();
        // the night grows: everyone
        options.add(gen(heart < 40 ? "The dark that feeds on a dying Heart" : "Shadows around the Heart", "everyone", "kill", "hostile", 25 + on.size() * 5, 2,
                (heart < 40
                        ? "The Heart of Everwyn is weak, and the things of the dark can smell it.\nThey come up from the caves and out of the deep woods, more of them every night.\nIf no one stands against them, the last light at the center of the world will go out.\nAll of you. Every people. Drive them back."
                        : "Night has fallen over Everwyn, and something is wrong with it.\nThe creatures of the dark are gathering around the Heart, drawn to its light like moths to a candle.\nIt does not matter tonight whose banner you march under.\nDrive them back, together, before the light begins to fade."),
                "minecraft:golden_carrot", 8, 3, 3, -3, null, null, 0, 0,
                "The last of the creatures fled screaming into the dark.\nFor one night, Valedorn and Aeloria, the Bridgeborn and the Underkin, fought on the same side.\nThe Heart of Everwyn glows a little brighter. It remembers who came.",
                "The creatures were too many, and the defenders too few.\nBy dawn, the grass around the Heart of Everwyn was trampled and black.\nIn the old courts the elves asked a bitter question: where was everyone?"));
        for (Lore.People pp : present) {
            String[] tribute = switch (pp) {
                case VALEDORN -> new String[]{"Iron for the Crown", "minecraft:iron_ingot", "24",
                        "A rider in the colors of the Iron Crown came through the gates at dawn, with a sealed letter and a tired horse.\nThe forges of the capital have gone cold, it said, and the noble houses are using it as an excuse to quarrel.\nThe King asks every loyal subject of Valedorn for iron.\nBring it, and the Crown will remember your name. Refuse, and the Crown will remember that too.",
                        "The forges of the capital roar back to life, and the noble houses fall silent.\nYour iron will become swords, and plows, and a new gate for the city.\nThe Iron Crown is pleased. That is a rare and useful thing.",
                        "The forges stayed cold.\nIn the capital, the noble houses whisper that the King's own people would not answer him.\nSomewhere in Valedorn, a rival house is smiling."};
                case AELORIA -> new String[]{"Seeds for the poisoned groves", "minecraft:oak_sapling", "16",
                        "In the oldest grove of Aeloria, where the trees were already ancient when the first human king was born, the leaves are turning grey.\nThe poison of the human mines has reached the roots.\nThe High Elves ask for saplings, young and strong, to plant where the old ones are dying.\nIt will take a hundred years for them to grow. Elves are patient. The poison is not.",
                        "The saplings were planted at moonrise, one for each tree that was lost.\nThe Moon Elves sang over them until dawn, a song older than Valedorn.\nIn a hundred years there will be a forest here again, and it will remember your hands.",
                        "The grey crept further through the grove, and no one came with seeds.\nThe elves did not complain. They simply sat beneath the dying trees, and remembered them, one by one."};
                case BRIDGEBORN -> new String[]{"Bread for the border villages", "minecraft:bread", "32",
                        "Winter is coming early to the border villages, and the storehouses are half empty.\nThe Iron Crown says the Bridgeborn are not its problem. The old courts say the same, more politely.\nNo one is coming to help. No one ever has.\nThe Bridgeborn will have to feed each other, as they always have.",
                        "The storehouses are full, and the smell of fresh bread drifts down every lane.\nNo crown sent it. No court blessed it. The Bridgeborn did it themselves.\nThis winter, no child of the border will go hungry.",
                        "The first snow fell on empty storehouses.\nThe Bridgeborn will survive the winter. They always do.\nBut they will remember that, this time, not even their own came through."};
                case UNDERKIN -> new String[]{"Coal for the halls under the hills", "minecraft:coal", "48",
                        "Deep beneath the hills, the great forges of the Underkin are burning low.\nThe Underkin owe nothing to either crown, and they will not beg them for anything.\nBut a forge needs feeding, and so does pride.\nBring coal. Lots of it. Ask no questions about what it will be used for.",
                        "The forges under the hills burn white-hot once more, and the tunnels ring with the sound of hammers.\nWhat the Underkin are making down there, no one on the surface knows.\nBut they are making a great deal of it.",
                        "The forges under the hills burned down to embers, and then to ash.\nThe Underkin went quiet, the way they do when they are deciding who to blame.\nOn the surface, nobody noticed. That may turn out to be a mistake."};
            };
            JsonObject trib = gen(tribute[0], "people:" + pp.name(), "item", tribute[1], Integer.parseInt(tribute[2]), 2, tribute[3],
                    "minecraft:emerald", 6, 4, 2, -2, null, null, 0, 0, tribute[4], tribute[5]);
            trib.addProperty("take", true);
            options.add(trib);
            for (Lore.People other : Lore.People.values()) {
                if (other == pp) continue;
                double f = lore.feud(pp, other);
                String O = Character.toUpperCase(other.display.charAt(0)) + other.display.substring(1);
                if (f >= 30 && !lore.atWar()) options.add(gen("A fragile truce with " + other.plain(), "people:" + pp.name(), "peace", other.name(), 1, 2,
                        "Under a white banner, envoys of " + other.display + " have come to " + pp.seat + ".\nThey bring no gifts and no apologies, only an offer: two hours of peace, to see if peace is still possible.\nFor that time, no one of " + pp.display + " may shed the blood of " + other.display + ".\nThe whole world is watching to see if your people can keep a promise.",
                        "minecraft:experience_bottle", 8, 0, 3, -2, pp.name(), other.name(), -15, 15,
                        "The two hours passed, and no blood was spilled.\nAt the end, the envoys of " + other.display + " bowed, very slightly, and went home.\nIt is not friendship. But it is a beginning.",
                        "So you chose your own path.\nThe white banner was trampled into the mud, and the envoys rode home in silence.\n" + O + " will remember this betrayal for a very long time."));
                if (f >= 60 && !lore.atWar()) options.add(gen("Strike at " + other.plain(), "people:" + pp.name(), "pvp", other.name(), 1, 1.5,
                        "The elders of " + pp.display + " met tonight behind closed doors, and when they came out their faces were hard.\n" + O + " have pushed too far, too many times.\nOne blow is all they ask. One life, to show the world that " + pp.display + " will not kneel.",
                        "minecraft:iron_ingot", 10, 3, -1, 0, pp.name(), other.name(), 10, -8,
                        "The blow was struck, and the message was delivered in blood.\nIn " + pp.seat + " they drink to it. In the lands of " + other.display + " they are already planning the answer.\nThe Heart of Everwyn dims, just a little.",
                        "No one struck. Perhaps it was mercy. Perhaps it was fear.\nThe elders of " + pp.display + " are furious.\nBut somewhere beneath the world, the Heart of Everwyn beats a little easier."));
            }
        }
        ServerPlayerEntity lucky = on.get(rnd.nextInt(on.size()));
        String ln = lucky.getGameProfile().getName();
        BlockPos spawn = server.getOverworld().getSpawnPos();
        JsonObject vision = gen("A vision at the old stones", "player:" + ln, "visit", "", 1, 1,
                "Last night you dreamed of the place where the world began.\nThere was a voice in the dream, low and green and very old, and it spoke your name.\nIt was the Heart of Everwyn. You are sure of it.\nIt wants you to go back to the beginning, alone. It did not say why.",
                "minecraft:ender_pearl", 4, 5, 2, 0, null, null, 0, 0,
                "You arrive, and for a moment the world goes still.\nBeneath your feet, far down, something vast and ancient is beating, slow as the seasons.\nThe Heart of Everwyn knows your name now. That may be a blessing. It may not.",
                "The dream fades with the morning, the way dreams do.\nWhatever was waiting at the old stones has gone quiet.\nYou will wonder, for a long time, what it wanted to tell you.");
        vision.addProperty("x", spawn.getX());
        vision.addProperty("z", spawn.getZ());
        vision.addProperty("dim", "minecraft:overworld");
        vision.addProperty("radius", 12);
        options.add(vision);
        options.add(gen("Bones for the oracle", "player:" + ln, "kill", "minecraft:skeleton", 6, 1.5,
                "There is an old woman in the border villages who reads the future in bones.\nShe sent a child to find you with a message: she has seen something, and she needs more bones to be sure.\nShe asked for you by name. She would not say what she saw.",
                "minecraft:lapis_lazuli", 16, 3, 1, 0, null, null, 0, 0,
                "The oracle cast the bones across her table, and was silent for a long time.\nThen she looked up at you and said only: soon. It is coming soon.\nShe would not say anything more, but she pressed something blue into your hand, for luck.",
                "The oracle waited until the candle burned down, and then she waited in the dark.\nWhatever she saw in the bones, she will carry it alone now."));
        options.add(gen("The wanderer's debt", "player:" + ln, "mine", "minecraft:coal_ore", 12, 1.5,
                "A wanderer stopped you on the road, hooded and leaning on a staff.\nYou once did me a kindness, they said, though you will not remember it.\nI need coal, dug fresh from the stone, for a fire that must not go out. Will you help an old friend?",
                "minecraft:golden_apple", 1, 2, 1, 0, null, null, 0, 0,
                "The wanderer took the coal without a word, and when you looked up again they were gone.\nIn your pack you found a golden apple you do not remember putting there.\nSome debts, it seems, run in both directions.",
                "When you went back to the road, the wanderer was gone.\nOnly footprints remained, and they led nowhere at all."));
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
        say(all, 0, Text.literal(RULE).formatted(Formatting.GOLD));
        say(all, 0, Text.literal("A NEW CHAPTER BEGINS  ").formatted(Formatting.YELLOW).append(Text.literal(title).formatted(Formatting.GOLD, Formatting.BOLD)));
        long t = narrate(all, 3000, intro, Formatting.YELLOW);
        say(all, t + 2500, Text.literal(RULE).formatted(Formatting.GOLD));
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
        lore.chronicle("chapter", "The chapter closes", "And so \"" + title + "\" came to its end. The ink is drying on its last page, and the next page is blank. What happens now has not yet been written.");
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
        b.append(tale(start, end, all));
        b.append("\n\n══════════  THE RECORD  ══════════\n");
        b.append(str(chapter, "title")).append(", ").append(DATE.format(Instant.ofEpochMilli(start))).append(" to ").append(DATE.format(Instant.ofEpochMilli(end)))
                .append(" (").append(plural(Math.max(1, Math.round((end - start) / (double) DAY)), "day")).append(")\n\n");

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
            if (counted(str(c, "goal"))) b.append(" (got ").append(c.get("progress").getAsInt()).append('/').append(num(c, "count", 1)).append(')');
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

    /* ======================= the tale: the chapter told as a story ======================= */

    private static final String[] ORDINALS = {"First", "Second", "Third", "Fourth", "Fifth", "Sixth", "Seventh", "Eighth", "Ninth", "Tenth",
            "Eleventh", "Twelfth", "Thirteenth", "Fourteenth", "Fifteenth", "Sixteenth", "Seventeenth", "Eighteenth", "Nineteenth", "Twentieth"};
    private static final List<String> IMPORTANCE = List.of("war", "hero", "calling", "heart", "feud", "rival", "pvp", "crime", "owner", "arrival");

    private String tale(long start, long end, List<JsonObject> callings) {
        StringBuilder b = new StringBuilder();
        String title = str(chapter, "title");
        b.append("THE TALE OF ").append(title.toUpperCase(Locale.ROOT)).append("\n\n");
        String intro = str(chapter, "intro").trim();
        if (!intro.isEmpty()) b.append(paragraphs(intro)).append("\n\n");

        Map<Integer, List<JsonObject>> byDay = new java.util.TreeMap<>();
        for (JsonObject e : lore.chronicleSince(start)) {
            if (str(e, "kind").equals("chapter")) continue;
            int day = (int) ((e.get("time").getAsLong() - start) / DAY);
            byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(e);
        }
        if (byDay.isEmpty()) b.append("And then... nothing. The peoples of Everwyn kept to themselves, and the Chronicle's pages stayed blank. Sometimes the quietest chapters are the ones that hide the most.\n\n");
        int lastDay = -1;
        for (Map.Entry<Integer, List<JsonObject>> d : byDay.entrySet()) {
            int day = d.getKey();
            int gap = day - lastDay - 1;
            if (lastDay >= 0 && gap >= 2)
                b.append("For ").append(gap).append(" days after that, the Chronicle records little. The peoples of Everwyn went about their lives, the Heart beat on, and the world waited.\n\n");
            lastDay = day;
            List<JsonObject> entries = d.getValue();
            b.append(day < ORDINALS.length ? "THE " + ORDINALS[day].toUpperCase(Locale.ROOT) + " DAY" : "DAY " + (day + 1)).append("\n");
            b.append(mood(entries)).append(' ');
            List<JsonObject> shown = entries;
            if (entries.size() > 10) {
                shown = entries.stream().sorted(java.util.Comparator.comparingInt(e -> {
                    int i = IMPORTANCE.indexOf(str(e, "kind"));
                    return i < 0 ? 99 : i;
                })).limit(10).sorted(java.util.Comparator.comparingLong(e -> e.get("time").getAsLong())).toList();
            }
            boolean first = true;
            for (JsonObject e : shown) {
                if (!first) b.append("\n\n");
                first = false;
                b.append(str(e, "text"));
            }
            if (entries.size() > shown.size())
                b.append("\n\nAnd there was more that day than any one page can hold: ").append(entries.size() - shown.size()).append(" other deeds are set down in the full Chronicle below.");
            b.append("\n\n");
        }
        b.append("EPILOGUE\n").append(epilogue(callings));
        return b.toString();
    }

    /** One opening line for a day, from what mostly happened. */
    private String mood(List<JsonObject> entries) {
        Map<String, Integer> kinds = new java.util.HashMap<>();
        for (JsonObject e : entries) kinds.merge(str(e, "kind"), 1, Integer::sum);
        boolean heartDown = entries.stream().anyMatch(e -> str(e, "kind").equals("heart") && str(e, "title").equals("Omen"));
        if (kinds.getOrDefault("war", 0) > 0) return pick("It was a day of steel and war horns.", "It was a day the borderlands will not forget.", "Blood was the color of that day.");
        if (kinds.getOrDefault("hero", 0) > 0) return pick("It was a day for heroes.", "Songs were born that day.");
        if (heartDown) return pick("It was a day of omens.", "Something shifted at the center of the world that day.");
        if (kinds.getOrDefault("pvp", 0) + kinds.getOrDefault("rival", 0) >= 2) return pick("It was a day of grudges.", "Old wounds opened that day, and new ones too.");
        if (kinds.getOrDefault("crime", 0) >= 2) return pick("It was a day of thieves and broken walls.", "Not every enemy carries a banner, and that day proved it.");
        if (kinds.getOrDefault("calling", 0) > 0) return pick("The callings came, and the peoples of Everwyn answered, or did not.", "Fate knocked on more than one door that day.");
        return pick("It was a quieter day, but not an idle one.", "The world turned, and the Chronicle took note.");
    }

    private String epilogue(List<JsonObject> callings) {
        StringBuilder b = new StringBuilder();
        double h0 = chapter.get("heartStart").getAsDouble(), h1 = lore.heartNow();
        String state = h1 >= 80 ? "blazing gold from root to crown" : h1 >= 60 ? "steady and warm" : h1 >= 40 ? "dim, like a lamp that needs oil" : h1 >= 20 ? "cracked and grey at the edges" : h1 >= 5 ? "dying, its branches going dark one by one" : "all but gone out";
        if (h1 < h0 - 8) b.append("When the chapter closed, the Heart of Everwyn was weaker than when it began. It had fallen from ").append(Math.round(h0)).append(" to ").append(Math.round(h1)).append(" and now stood ").append(state).append(". Whatever the peoples of Everwyn did in these days, the Heart paid for it.");
        else if (h1 > h0 + 8) b.append("When the chapter closed, the Heart of Everwyn was stronger than when it began. It had risen from ").append(Math.round(h0)).append(" to ").append(Math.round(h1)).append(" and now stood ").append(state).append(". Something in these days had healed it, at least a little.");
        else b.append("When the chapter closed, the Heart of Everwyn stood much as it had at the start, ").append(state).append(". The world had not been saved, but it had not been lost either.");

        Map<String, Double> f1 = lore.feudsNow();
        String worst = null;
        double hot = 0;
        for (Map.Entry<String, Double> e : f1.entrySet()) if (e.getValue() > hot) { hot = e.getValue(); worst = e.getKey(); }
        if (worst != null && hot >= 30) {
            String[] p = worst.split("\\|");
            Lore.People a = Lore.parse(p[0]), z = Lore.parse(p[1]);
            if (a != null && z != null) b.append("\n\nThe bitterest hatred in the land now lay between ").append(a.display).append(" and ").append(z.display).append(hot >= 60 ? ". Their banners are sewn, their blades are sharp, and every child on both sides knows the other's name as a curse." : ". It has not yet come to open war, but no one would bet on that lasting.");
        } else b.append("\n\nFor all their old grudges, the four peoples ended these days without a war in front of them. That kind of peace never lasts. But it is worth noticing while it does.");

        Map<String, Integer> answered = new LinkedHashMap<>();
        for (JsonObject c : callings) if (str(c, "state").equals("done") && c.has("doneBy")) for (JsonElement e : c.getAsJsonArray("doneBy")) answered.merge(e.getAsString(), 1, Integer::sum);
        JsonObject killers = chapter.getAsJsonObject("stats").getAsJsonObject("killers");
        String hero = answered.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        String deadly = killers.entrySet().stream().max(java.util.Comparator.comparingInt(e -> e.getValue().getAsInt())).map(Map.Entry::getKey).orElse(null);
        if (hero != null) b.append("\n\nOf all who walked Everwyn in these days, none answered the call more often than ").append(hero).append(".");
        if (deadly != null) b.append(hero != null && hero.equals(deadly) ? " And none left more bodies behind them, either. Hero or monster? The next chapter may decide." : (hero != null ? " And" : "\n\n") + (hero != null ? " none" : "None") + " left more bodies behind them than " + deadly + ". The peoples of Everwyn will be watching that name.");
        long failed = callings.stream().filter(c -> str(c, "state").equals("failed")).count();
        if (failed > 0) b.append("\n\n").append(failed == 1 ? "One calling" : failed + " callings").append(" went unanswered, and the story bent around ").append(failed == 1 ? "it" : "each of them").append(" like a river around a stone.");
        b.append("\n\nAnd so this chapter ends. The ink is drying. The next page is blank, and what is written on it has not yet been decided.");
        return b.toString();
    }

    /** Owner's text: single line breaks join into flowing sentences, blank lines start a new paragraph. */
    private static String paragraphs(String text) {
        StringBuilder b = new StringBuilder();
        for (String para : text.split("\\n\\s*\\n")) {
            if (b.length() > 0) b.append("\n\n");
            b.append(String.join(" ", java.util.Arrays.stream(para.split("\\n")).map(String::trim).filter(s -> !s.isEmpty()).toList()));
        }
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
                || (target.startsWith("player:") && target.length() > 7)
                || (target.startsWith("guild:") && target.length() > 6)))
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
            case "staff" -> {
                thing = str(in, "thing").replaceAll("\\p{Cntrl}", " ").trim();
                if (thing.length() > 150) thing = thing.substring(0, 150);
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
    /** Staff decide a "staff" calling (or any running calling): done (reward to the named players, or everyone it was for who is online) or failed. */
    private void credit(List<String> names) {
        for (String n : names) answered.merge(n, 1, Integer::sum);
    }

    /** Player name -> callings they finished, across all chapters (leaderboard). */
    synchronized Map<String, Integer> answeredTotals() {
        return new LinkedHashMap<>(answered);
    }

    synchronized String judge(String uid, boolean done, String players) {
        if (chapter == null) throw new IllegalArgumentException("No chapter is running");
        for (JsonObject c : active()) if (str(c, "uid").equals(uid)) {
            if (done) {
                List<String> who = new ArrayList<>();
                if (players != null) for (String n : players.split("[,\\s]+")) if (n.matches("[A-Za-z0-9_]{3,16}")) who.add(n);
                if (who.isEmpty()) who = onlineMatching(c);
                succeed(c, who);
                save();
                return "Marked \"" + str(c, "title") + "\" as done" + (who.isEmpty() ? "" : " for " + String.join(", ", who));
            }
            fail(c, null);
            save();
            return "Marked \"" + str(c, "title") + "\" as failed";
        }
        throw new IllegalArgumentException("That calling isn't active");
    }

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
        if (target.startsWith("guild:")) {
            Guilds.Guild g = Guilds.of(p.getUuid());
            return g != null && g.id().equals(target.substring(6));
        }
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
        if (target.startsWith("guild:")) {
            Guilds.Guild g = Guilds.cachedById(target.substring(6));
            return g == null ? "a guild" : "the guild " + g.name();
        }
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
            case "story" -> "Just the story";
            case "staff" -> (thing.isEmpty() ? "Do what the story asks" : thing) + " (staff will check)";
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
        String prog = !counted(str(c, "goal")) ? "" : " (" + c.get("progress").getAsInt() + "/" + num(c, "count", 1) + ")";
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

    private static List<String> linesOf(JsonObject c, String key, String[][] fallback) {
        List<String> out = new ArrayList<>();
        if (c.has(key) && c.get(key).isJsonArray()) for (JsonElement e : c.getAsJsonArray(key)) if (!e.getAsString().isBlank()) out.add(e.getAsString());
        if (out.isEmpty()) {
            // pick the default lines once per calling, so the chat and the Chronicle tell the same story
            JsonArray picked = new JsonArray();
            for (String s : fallback[new Random().nextInt(fallback.length)]) picked.add(s);
            c.add(key, picked);
            picked.forEach(e -> out.add(e.getAsString()));
        }
        return out;
    }

    private String pick(String... options) {
        return options[rnd.nextInt(options.length)];
    }

    /** All the lines of an outcome as one paragraph, for the Chronicle. */
    private static String firstLine(JsonObject c, String key) {
        if (!c.has(key) || !c.get(key).isJsonArray()) return "";
        List<String> parts = new ArrayList<>();
        for (JsonElement e : c.getAsJsonArray(key)) {
            String s = e.getAsString().trim();
            if (s.isEmpty()) continue;
            parts.add(s.matches(".*[.!?…\"”]$") ? s : s + ".");
        }
        return String.join(" ", parts);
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
            if (o.has("answered")) o.getAsJsonObject("answered").entrySet().forEach(e -> answered.put(e.getKey(), e.getValue().getAsInt()));
            else if (chapter != null && chapter.has("callings")) {
                // first start with this version: count what the running chapter already has
                for (JsonElement e : chapter.getAsJsonArray("callings")) {
                    JsonObject c = e.getAsJsonObject();
                    if (str(c, "state").equals("done") && c.has("doneBy")) for (JsonElement n : c.getAsJsonArray("doneBy")) answered.merge(n.getAsString(), 1, Integer::sum);
                }
            }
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
        JsonObject an = new JsonObject();
        answered.forEach(an::addProperty);
        o.add("answered", an);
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
