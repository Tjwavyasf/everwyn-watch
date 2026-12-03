package dev.mrwavy.everwynwatch;

import com.mojang.authlib.GameProfile;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Works around a Ledger bug: when a record comes from someone not yet in Ledger's players table, Ledger inserts
 * them without a name, the database rejects it and the whole batch (real players' breaks too) is never saved.
 * Called from {@link dev.mrwavy.everwynwatch.mixin.LedgerQueueMixin} when Ledger queues a record; adds the
 * missing player row (id + name) on a background thread. Ledger retries failed batches, so they then go through.
 */
public final class LedgerFix {
    static volatile LedgerBridge bridge;
    private static final Set<UUID> checked = ConcurrentHashMap.newKeySet();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Everwyn Ledger fix");
        t.setDaemon(true);
        return t;
    });
    private static volatile Method getProfile;
    private static volatile boolean broken;
    static volatile int added;

    private LedgerFix() {}

    /** Ledger's server thread; must be quick and never throw. */
    public static void onQueued(Object action) {
        if (broken || action == null) return;
        try {
            Method m = getProfile;
            if (m == null) {
                Class<?> type = Class.forName("com.github.quiltservertools.ledger.actions.ActionType", false, action.getClass().getClassLoader());
                m = getProfile = type.getMethod("getSourceProfile");
            }
            if (!(m.invoke(action) instanceof GameProfile gp) || gp.getId() == null) return;
            UUID id = gp.getId();
            if (!checked.add(id)) return;
            LedgerBridge b = bridge;
            if (b == null) {
                checked.remove(id);
                return;
            }
            String name = gp.getName();
            EXEC.execute(() -> {
                try {
                    if (b.ensurePlayer(id, name)) {
                        added++;
                        EverwynWatch.LOG.info("Everwyn fixed a Ledger record: added missing player {} ({}) so Ledger can save it", name, id);
                    }
                } catch (Throwable t) {
                    checked.remove(id); // try again next time
                    EverwynWatch.LOG.debug("Everwyn couldn't add {} to Ledger's players", id, t);
                }
            });
        } catch (Throwable t) {
            broken = true; // a Ledger version this doesn't understand: stay out of the way
            EverwynWatch.LOG.warn("Everwyn's Ledger fix doesn't work with this Ledger version and turned itself off", t);
        }
    }
}
