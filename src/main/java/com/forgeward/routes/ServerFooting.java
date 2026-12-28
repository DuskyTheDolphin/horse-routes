package com.forgeward.routes;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * On the server thread it copies the loaded chunk sections round the plan's reach; the plan runs on its own thread. Never on the
 * server tick.
 */
public final class ServerFooting {
    private ServerFooting() {}

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "forgeward-routes-server-footing"); t.setDaemon(true); return t; });
    public static volatile double lastCopyMs = -1, lastPlanMs = -1;
    public static volatile int lastSections = -1, lastNotReady = -1;

    private static long repCopies, repNotReady; private static int repTick;
    public static void report(net.minecraft.server.MinecraftServer s) {
        if (++repTick < 1200) return;
        repTick = 0;
        long c = SnapshotProbe.SERVER_COPIES.get(), n = SnapshotProbe.SERVER_NOT_READY.get();
        if (c == repCopies) return;
        Routes.LOG.info("[forgeward_routes] server footing copies (getChunkNow, never waits): {} copies in the last minute, {} chunks skipped as not ready (not FULL now, read as unloaded), slowest copy {} ms; since start {} copies, {} skipped",
                c - repCopies, n - repNotReady, String.format(java.util.Locale.ROOT, "%.2f", SnapshotProbe.serverSlowestMs), c, n);
        repCopies = c; repNotReady = n;
    }

    public static <T> CompletableFuture<T> run(java.util.function.Supplier<T> job) { return CompletableFuture.supplyAsync(job, EXEC); }

    /** Server thread: copy, then plan on the footing thread. The future completes there; hop back to the server thread to act on it. */
    public static CompletableFuture<Footing.Plan> plan(ServerLevel l, Route r, Footing.Horse h, Footing.Ask ask, double x, double y, double z, boolean water, double arc) {
        double reach = ask.half + ask.stray + 4, lo = y, hi = y, bx0 = x, bx1 = x, bz0 = z, bz1 = z;
        for (double a = Math.max(0, arc - 6); a <= Math.min(r.length, arc + ask.ahead + 6); a += 2) {
            double[] p = r.at(a);
            bx0 = Math.min(bx0, p[0]); bx1 = Math.max(bx1, p[0]); bz0 = Math.min(bz0, p[2]); bz1 = Math.max(bz1, p[2]); lo = Math.min(lo, p[1]); hi = Math.max(hi, p[1]);
        }
        SnapshotProbe sp = new SnapshotProbe(l, Mth.floor(bx0 - reach), Mth.floor(lo) - 12, Mth.floor(bz0 - reach), Mth.floor(bx1 + reach), Mth.floor(hi) + 16, Mth.floor(bz1 + reach));
        lastCopyMs = sp.copyMs; lastSections = sp.sectionsCopied; lastNotReady = sp.notReady;
        Footing.Maker m = new Footing.Maker(sp);
        return CompletableFuture.supplyAsync(() -> {
            long t0 = System.nanoTime();
            Footing.Plan p = Footing.planBest(m, r, h, ask, x, y, z, water, arc);
            lastPlanMs = (System.nanoTime() - t0) / 1e6;
            return p;
        }, EXEC);
    }
}
