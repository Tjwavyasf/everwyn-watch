package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.inventory.DoubleInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Taken from chests": works without Ledger. When a player opens a chest/barrel/shulker/modded container block, its
 * contents are copied; when they close it, what's missing is what they took. Takes from containers mostly filled by
 * someone else (or of unknown owner) are logged, and staff can undo one: the items go back in the chest and, if the
 * taker still has them, are taken back from them (online or offline).
 * Saved to config/everwyn-watch-chest-takes.json.
 */
final class ChestLog {
    private static final Gson GSON = new Gson();
    private static final int MAX_ENTRIES = 3000, MAX_CONTAINERS = 20000, MAX_NBT = 30000;

    /** A container a player has open right now. */
    private record Open(ServerWorld world, BlockPos pos, Inventory inv, ScreenHandler handler, Map<String, Integer> before, Map<String, ItemStack> samples) {}

    private final MinecraftServer server;
    private final Path file;
    private final Map<UUID, Open> open = new HashMap<>();
    private final Map<UUID, ScreenHandler> seen = new HashMap<>();
    private final Deque<JsonObject> entries = new ArrayDeque<>();
    /** "dim|x|y|z" -> player name -> items put in (decides whose chest it is). */
    private final Map<String, Map<String, Integer>> putters = new LinkedHashMap<>(16, 0.75f, true);
    /** Hears about thefts from other people's chests (the story reacts to them). */
    volatile Lore lore;
    /** thief>owner -> when the story last heard about it (one story per pair every 30 minutes). */
    private final Map<String, Long> loreTold = new HashMap<>();
    private long nextId = 1;
    private volatile boolean dirty;
    private int ticks;

    ChestLog(MinecraftServer server, Path file) {
        this.server = server;
        this.file = file;
        load();
    }

    // ------------------------------------------------------------------ watching (server thread)

    void tick() {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            ScreenHandler h = p.currentScreenHandler;
            ScreenHandler last = seen.get(p.getUuid());
            if (h == last) continue;
            seen.put(p.getUuid(), h);
            finish(p); // a different screen than before: the last container (if any) is closed
            if (h != null && h != p.playerScreenHandler) begin(p, h);
        }
        if (++ticks % 1200 == 0) {
            seen.keySet().removeIf(id -> server.getPlayerManager().getPlayer(id) == null);
            if (dirty) saveAsync();
        }
    }

    void onLeave(ServerPlayerEntity p) {
        finish(p);
        seen.remove(p.getUuid());
    }

    void stop() {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) finish(p);
        if (dirty) save(snapshot());
    }

    /** The player just opened a screen: if it's a container block they're looking at, copy what's inside. */
    private void begin(ServerPlayerEntity p, ScreenHandler h) {
        HitResult hit = p.raycast(6, 0, false);
        if (!(hit instanceof BlockHitResult bh) || hit.getType() != HitResult.Type.BLOCK) return;
        ServerWorld w = p.getServerWorld();
        BlockPos pos = bh.getBlockPos();
        Inventory inv = inventory(w, pos);
        if (inv == null || !shows(h, inv, w.getBlockEntity(pos))) return;
        Map<String, ItemStack> samples = new HashMap<>();
        open.put(p.getUuid(), new Open(w, pos.toImmutable(), inv, h, count(inv, samples), samples));
    }

    /** The container screen closed: compare with what was inside when it opened. */
    private void finish(ServerPlayerEntity p) {
        Open o = open.remove(p.getUuid());
        if (o == null) return;
        Map<String, ItemStack> samples = new HashMap<>(o.samples());
        Map<String, Integer> after = count(o.inv(), samples);
        List<Object[]> taken = new ArrayList<>(), put = new ArrayList<>();
        int putTotal = 0;
        for (String k : union(o.before(), after)) {
            int d = after.getOrDefault(k, 0) - o.before().getOrDefault(k, 0);
            if (d < 0) taken.add(new Object[]{samples.get(k), -d});
            if (d > 0) { put.add(new Object[]{samples.get(k), d}); putTotal += d; }
        }
        String name = p.getGameProfile().getName();
        String key = key(o.world(), o.pos());
        if (putTotal > 0) {
            putters.computeIfAbsent(key, x -> new HashMap<>()).merge(name, putTotal, Integer::sum);
            while (putters.size() > MAX_CONTAINERS) putters.remove(putters.keySet().iterator().next());
            dirty = true;
        }
        if (taken.isEmpty()) return;
        String owner = owner(key);
        if (name.equals(owner)) return; // their own chest
        if (owner != null && Guilds.installed()) { // a guildmate's chest counts as shared
            var op = server.getUserCache() == null ? java.util.Optional.<com.mojang.authlib.GameProfile>empty() : server.getUserCache().findByName(owner);
            if (op.isPresent() && Guilds.sameGuild(p.getUuid(), op.get().getId())) return;
        }
        JsonObject e = new JsonObject();
        e.addProperty("id", nextId++);
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("player", name);
        e.addProperty("uuid", p.getUuidAsString());
        e.addProperty("dim", o.world().getRegistryKey().getValue().toString());
        e.addProperty("x", o.pos().getX());
        e.addProperty("y", o.pos().getY());
        e.addProperty("z", o.pos().getZ());
        e.addProperty("block", o.world().getBlockState(o.pos()).getBlock().getName().getString());
        if (owner != null) e.addProperty("owner", owner);
        e.add("taken", stacks(taken));
        if (!put.isEmpty()) e.add("put", stacks(put));
        if (owner != null && lore != null && System.currentTimeMillis() - loreTold.getOrDefault(name + ">" + owner, 0L) > 30 * 60_000L) {
            loreTold.put(name + ">" + owner, System.currentTimeMillis());
            Lore l = lore;
            String dim = o.world().getRegistryKey().getValue().toString();
            int x = o.pos().getX(), y = o.pos().getY(), z = o.pos().getZ();
            try { l.onCrime("theft", name, owner, dim, x, y, z); } catch (Exception ex) { EverwynWatch.LOG.debug("lore theft", ex); }
        }
        synchronized (entries) {
            entries.addLast(e);
            while (entries.size() > MAX_ENTRIES) entries.removeFirst();
        }
        dirty = true;
    }

    /** Whose chest: whoever put the most items in (at least 8), or null if nobody is known. */
    private String owner(String key) {
        Map<String, Integer> m = putters.get(key);
        if (m == null) return null;
        String best = null;
        int n = 7;
        for (var en : m.entrySet()) if (en.getValue() > n) { best = en.getKey(); n = en.getValue(); }
        return best;
    }

    // ------------------------------------------------------------------ undo (server thread)

    String undo(long id, boolean takeBack, String by) {
        JsonObject e = null;
        synchronized (entries) {
            for (JsonObject x : entries) if (x.get("id").getAsLong() == id) e = x;
        }
        if (e == null) throw new IllegalArgumentException("That entry is gone (the log keeps the last " + MAX_ENTRIES + ")");
        if (e.has("undoneBy")) throw new IllegalArgumentException("Already undone by " + e.get("undoneBy").getAsString());
        String dim = e.get("dim").getAsString();
        ServerWorld w = null;
        for (ServerWorld sw : server.getWorlds()) if (sw.getRegistryKey().getValue().toString().equals(dim)) w = sw;
        if (w == null) throw new IllegalArgumentException("Unknown world");
        BlockPos pos = new BlockPos(e.get("x").getAsInt(), e.get("y").getAsInt(), e.get("z").getAsInt());
        if (!w.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4))
            throw new IllegalArgumentException("That chest isn't loaded right now. Try again when a player is near it.");
        Inventory inv = inventory(w, pos);
        if (inv == null) throw new IllegalArgumentException("The chest isn't there any more");

        List<ItemStack> items = new ArrayList<>();
        for (JsonElement el : e.getAsJsonArray("taken")) {
            ItemStack st = fromJson(el.getAsJsonObject());
            if (!st.isEmpty()) items.add(st);
        }
        // take back from the player first (so they can't keep both)
        String player = e.get("player").getAsString();
        int wanted = 0, got = 0;
        for (ItemStack st : items) wanted += st.getCount();
        String takeNote = "";
        if (takeBack) {
            try {
                got = takeFrom(UUID.fromString(e.get("uuid").getAsString()), items);
                takeNote = got >= wanted ? " Took it all back from " + player + "." : got > 0 ? " Took " + got + " of " + wanted + " back from " + player + " (they don't have the rest any more)." : " " + player + " doesn't have any of it any more.";
            } catch (Exception ex) {
                takeNote = " Couldn't take it back from " + player + ": " + ex.getMessage();
            }
        }
        // put everything back in the chest; what doesn't fit drops on top of it
        int dropped = 0;
        for (ItemStack st : items) {
            ItemStack rest = insert(inv, st.copy());
            if (!rest.isEmpty()) {
                dropped += rest.getCount();
                ItemEntity ie = new ItemEntity(w, pos.getX() + .5, pos.getY() + 1.1, pos.getZ() + .5, rest);
                ie.setToDefaultPickupDelay();
                w.spawnEntity(ie);
            }
        }
        inv.markDirty();
        e.addProperty("undoneBy", by);
        e.addProperty("undoneAt", System.currentTimeMillis());
        dirty = true;
        return "Put back " + wanted + " item" + (wanted == 1 ? "" : "s") + " in the " + e.get("block").getAsString() + " at " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "."
                + (dropped > 0 ? " " + dropped + " didn't fit and were dropped on top of it." : "") + takeNote;
    }

    /** Removes up to these items from the player's inventory (online, or their save file). Returns how many. */
    private int takeFrom(UUID id, List<ItemStack> items) throws Exception {
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
        int got = 0;
        if (p != null) {
            var pinv = p.getInventory();
            for (ItemStack want : items) {
                int need = want.getCount();
                for (int i = 0; i < pinv.size() && need > 0; i++) {
                    ItemStack have = pinv.getStack(i);
                    if (!have.isEmpty() && ItemStack.canCombine(have, want)) {
                        int n = Math.min(need, have.getCount());
                        have.decrement(n);
                        need -= n;
                        got += n;
                    }
                }
            }
            pinv.markDirty();
            p.playerScreenHandler.sendContentUpdates();
            return got;
        }
        Path f = server.getSavePath(WorldSavePath.PLAYERDATA).resolve(id + ".dat");
        if (!Files.exists(f)) throw new IllegalArgumentException("no save file");
        NbtCompound root = NbtIo.readCompressed(f.toFile());
        NbtList list = root.getList("Inventory", 10);
        for (ItemStack want : items) {
            int need = want.getCount();
            for (int i = 0; i < list.size() && need > 0; i++) {
                NbtCompound c = list.getCompound(i);
                ItemStack have = ItemStack.fromNbt(c);
                if (!have.isEmpty() && ItemStack.canCombine(have, want)) {
                    int n = Math.min(need, have.getCount());
                    need -= n;
                    got += n;
                    if (n >= have.getCount()) {
                        list.remove(i);
                        i--;
                    } else {
                        c.putByte("Count", (byte) (have.getCount() - n));
                    }
                }
            }
        }
        root.put("Inventory", list);
        Path tmp = f.resolveSibling(f.getFileName() + ".everwyn.tmp");
        NbtIo.writeCompressed(root, tmp.toFile());
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        return got;
    }

    /** Puts a stack into the inventory (filling matching stacks first). Returns what didn't fit. */
    private static ItemStack insert(Inventory inv, ItemStack st) {
        for (int i = 0; i < inv.size() && !st.isEmpty(); i++) {
            ItemStack have = inv.getStack(i);
            if (!have.isEmpty() && ItemStack.canCombine(have, st) && inv.isValid(i, st)) {
                int room = Math.min(have.getMaxCount(), inv.getMaxCountPerStack()) - have.getCount();
                int n = Math.min(room, st.getCount());
                if (n > 0) {
                    have.increment(n);
                    st.decrement(n);
                }
            }
        }
        for (int i = 0; i < inv.size() && !st.isEmpty(); i++) {
            if (inv.getStack(i).isEmpty() && inv.isValid(i, st)) {
                int n = Math.min(st.getCount(), Math.min(st.getMaxCount(), inv.getMaxCountPerStack()));
                inv.setStack(i, st.copyWithCount(n));
                st.decrement(n);
            }
        }
        return st;
    }

    // ------------------------------------------------------------------ for the app (web thread)

    /** Newest first. player = only takes by this player; all = also their own chests' unknown-owner takes. */
    JsonObject json(String player, int limit) {
        JsonArray arr = new JsonArray();
        synchronized (entries) {
            var it = entries.descendingIterator();
            while (it.hasNext() && arr.size() < limit) {
                JsonObject e = it.next();
                if (player != null && !player.isBlank() && !e.get("player").getAsString().equalsIgnoreCase(player.trim())
                        && !(e.has("owner") && e.get("owner").getAsString().equalsIgnoreCase(player.trim()))) continue;
                JsonObject o = e.deepCopy();
                o.add("taken", forApp(e.getAsJsonArray("taken")));
                if (e.has("put")) o.add("put", forApp(e.getAsJsonArray("put")));
                arr.add(o);
            }
        }
        JsonObject o = new JsonObject();
        o.add("entries", arr);
        return o;
    }

    private static JsonArray forApp(JsonArray stacks) {
        JsonArray out = new JsonArray();
        for (JsonElement el : stacks) {
            JsonObject it = Inventories.item(fromJson(el.getAsJsonObject()), -1);
            if (it != null) out.add(it);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    /** The container block's inventory (both halves of a double chest), or null. */
    private static Inventory inventory(ServerWorld w, BlockPos pos) {
        if (!w.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return null;
        BlockState st = w.getBlockState(pos);
        if (st.getBlock() instanceof ChestBlock chest) {
            Inventory inv = ChestBlock.getInventory(chest, st, w, pos, true);
            if (inv != null) return inv;
        }
        BlockEntity be = w.getBlockEntity(pos);
        return be instanceof Inventory inv ? inv : null;
    }

    /** True if the open screen shows this inventory (so it's really the block they clicked). */
    private static boolean shows(ScreenHandler h, Inventory inv, BlockEntity be) {
        for (Slot s : h.slots) {
            if (s.inventory == inv || (be != null && s.inventory == be)) return true;
            if (s.inventory instanceof DoubleInventory d && be instanceof Inventory bi && d.isPart(bi)) return true;
        }
        return false;
    }

    private static Map<String, Integer> count(Inventory inv, Map<String, ItemStack> samples) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isEmpty()) continue;
            String k = Registries.ITEM.getId(st.getItem()) + (st.hasNbt() ? st.getNbt().toString() : "");
            m.merge(k, st.getCount(), Integer::sum);
            samples.putIfAbsent(k, st.copyWithCount(1));
        }
        return m;
    }

    private static java.util.Set<String> union(Map<String, Integer> a, Map<String, Integer> b) {
        java.util.Set<String> s = new java.util.HashSet<>(a.keySet());
        s.addAll(b.keySet());
        return s;
    }

    private static JsonArray stacks(List<Object[]> list) {
        JsonArray arr = new JsonArray();
        for (Object[] x : list) {
            ItemStack st = (ItemStack) x[0];
            int n = (Integer) x[1];
            JsonObject o = new JsonObject();
            o.addProperty("id", Registries.ITEM.getId(st.getItem()).toString());
            o.addProperty("count", n);
            if (st.hasNbt()) {
                String nbt = st.getNbt().toString();
                if (nbt.length() <= MAX_NBT) o.addProperty("nbt", nbt);
                else o.addProperty("bigNbt", true);
            }
            arr.add(o);
        }
        return arr;
    }

    private static ItemStack fromJson(JsonObject o) {
        try {
            var item = Registries.ITEM.get(new net.minecraft.util.Identifier(o.get("id").getAsString()));
            int n = o.get("count").getAsInt();
            ItemStack st = new ItemStack(item, Math.max(1, n));
            if (o.has("nbt")) st.setNbt(StringNbtReader.parse(o.get("nbt").getAsString()));
            st.setCount(n);
            return st;
        } catch (Exception ex) {
            return ItemStack.EMPTY;
        }
    }

    private static String key(ServerWorld w, BlockPos p) {
        return w.getRegistryKey().getValue() + "|" + p.getX() + "|" + p.getY() + "|" + p.getZ();
    }

    private JsonObject snapshot() {
        JsonObject root = new JsonObject();
        root.addProperty("nextId", nextId);
        JsonArray arr = new JsonArray();
        synchronized (entries) {
            entries.forEach(arr::add);
        }
        root.add("entries", arr);
        JsonObject pm = new JsonObject();
        for (var en : putters.entrySet()) {
            JsonObject m = new JsonObject();
            en.getValue().forEach(m::addProperty);
            pm.add(en.getKey(), m);
        }
        root.add("putters", pm);
        dirty = false;
        return root;
    }

    private void saveAsync() {
        JsonObject copy = snapshot().deepCopy();
        Thread t = new Thread(() -> save(copy), "EverwynWatch-ChestLog");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void save(JsonObject root) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(root, w);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not save {}", file, e);
        }
    }

    private void load() {
        if (!Files.exists(file)) return;
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(r).getAsJsonObject();
            nextId = root.has("nextId") ? root.get("nextId").getAsLong() : 1;
            for (JsonElement el : root.getAsJsonArray("entries")) entries.addLast(el.getAsJsonObject());
            if (root.has("putters")) for (var en : root.getAsJsonObject("putters").entrySet()) {
                Map<String, Integer> m = new HashMap<>();
                for (var p : en.getValue().getAsJsonObject().entrySet()) m.put(p.getKey(), p.getValue().getAsInt());
                putters.put(en.getKey(), m);
            }
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not read {}", file, e);
        }
    }
}
