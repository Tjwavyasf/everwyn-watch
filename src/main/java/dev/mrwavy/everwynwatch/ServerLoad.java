package dev.mrwavy.everwynwatch;

/**
 * Keeps the map from adding load when the server is struggling.
 * <ul>
 *   <li>The map reads saved chunks through the server's own chunk storage. That is the same queue the server uses to
 *   load chunks for players, so reads are rationed (a shared budget per second) and paused for a while when a read
 *   is slow.</li>
 *   <li>When the server is behind (slow ticks, or no tick for a second), the map draws nothing new and uses what it
 *   already has.</li>
 * </ul>
 */
final class ServerLoad {
    private ServerLoad() {}

    /** Saved-chunk reads allowed per second for the whole map (2D tiles and 3D chunks together), and the burst size. */
    private static final double READS_PER_SECOND = 20, BURST = 64;
    /** After a slow chunk read, leave the server's chunk storage alone this long. */
    private static final long IO_BACKOFF_MS = 30_000;
    /** Average tick time (ms) above which the server counts as behind. 50 ms = 20 TPS. */
    private static final double BUSY_MSPT = 45;

    private static volatile double avgMspt = 0;
    private static volatile long lastTick = 0, ioPausedUntil = 0, busyLogged = 0;
    private static double tokens = BURST;
    private static long refilled = System.nanoTime();

    /** Server thread, every tick. */
    static void tick(double avg) {
        avgMspt = avg;
        lastTick = System.currentTimeMillis();
    }

    /** True while the server is behind or frozen. */
    static boolean busy() {
        long now = System.currentTimeMillis();
        boolean frozen = lastTick != 0 && now - lastTick > 1000;
        return frozen || avgMspt > BUSY_MSPT;
    }

    /** True while saved chunks may be read at all (server keeping up, storage not slow). */
    static boolean mayReadSaved() {
        return !busy() && System.currentTimeMillis() >= ioPausedUntil;
    }

    /** Takes {@code n} reads from the budget, or none (returns false) if there isn't enough right now. */
    static synchronized boolean takeReads(int n) {
        if (n <= 0) return true;
        if (!mayReadSaved()) return false;
        long t = System.nanoTime();
        tokens = Math.min(BURST, tokens + (t - refilled) / 1e9 * READS_PER_SECOND);
        refilled = t;
        if (tokens < n) return false;
        tokens -= n;
        return true;
    }

    /** A chunk read took too long: the server's storage is backed up, so stop reading for a while. */
    static void readWasSlow() {
        long now = System.currentTimeMillis();
        ioPausedUntil = now + IO_BACKOFF_MS;
        if (now - busyLogged > 10 * 60_000) {
            busyLogged = now;
            EverwynWatch.LOG.info("Everwyn Watch: the server's chunk storage is slow right now, so the map stops reading saved chunks for {} s at a time until it catches up", IO_BACKOFF_MS / 1000);
        }
    }
}
