package com.forgeward.routes;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;

/**
 * DH is optional and read by reflection (its API, javap 3.3.3): DhApi.Delayed.worldProxy lists the loaded levels,
 * DhApi.Delayed.terrainRepo.getColumnDataAtBlockPos(level, x, z, cache) answers a column as DhApiTerrainDataPoint[]
 * (bottomYBlockPos, topYBlockPos, blockStateWrapper). Its reads block (CompletableFuture.get inside), so they run on our own
 * thread, never the server's. At server start it reads a few columns round the world spawn and says whether DH answers on a
 * dedicated server, how fast, and what it found: the one line that tells 2E whether its rough plan can lean on DH or must read
 * region files.
 */
public final class DhTerrain {
    private DhTerrain() {}

    public static volatile String lastProbe = "not run";
    static final int READ_WAIT_S = 5;

    /** After the server has started: a daemon thread waits for DH's world to load (up to 3 tries, 20 s apart), then reads 64 columns. */
    public static void probeLater(MinecraftServer server) {
        if (!ModList.get().isLoaded("distanthorizons")) { lastProbe = "absent"; Routes.LOG.info("[forgeward_routes] DH terrain on the server: DH absent, the rough plan reads region files"); return; }
        BlockPos spawn = server.overworld().getSharedSpawnPos();
        Thread t = new Thread(() -> {
            String out = "no answer";
            for (int tries = 1; tries <= 3; tries++) {
                try { Thread.sleep(20_000); } catch (InterruptedException e) { return; }
                out = probe(spawn.getX(), spawn.getZ(), tries);
                if (out.startsWith("answers")) break;
            }
            lastProbe = out;
            Routes.LOG.info("[forgeward_routes] DH terrain on the server: {}", out);
        }, "forgeward-routes-dh-probe");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    static String probe(int sx, int sz, int tries) {
        try {
            Class<?> delayed = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed");
            Object proxy = field(delayed, "worldProxy"), repo = field(delayed, "terrainRepo");
            if (proxy == null || repo == null) return "API not ready (worldProxy " + (proxy != null) + ", terrainRepo " + (repo != null) + ", try " + tries + ")";
            boolean loaded = (Boolean) call(proxy, "worldLoaded");
            if (!loaded) return "world not loaded in DH (try " + tries + ")";
            Object over = null; StringBuilder names = new StringBuilder();
            for (Object w : (Iterable<?>) call(proxy, "getAllLoadedLevelWrappers")) {
                String n = String.valueOf(call(w, "getDimensionName"));
                names.append(names.length() == 0 ? "" : ", ").append(n);
                if (n.contains("overworld")) over = w;
            }
            if (over == null) return "no overworld level among DH's loaded levels [" + names + "] (try " + tries + ")";
            Class<?> cacheIf = Class.forName("com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataCache");
            Class<?> levelIf = Class.forName("com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper");
            Method col = repo.getClass().getMethod("getColumnDataAtBlockPos", levelIf, int.class, int.class, cacheIf);
            col.setAccessible(true);
            Object cache = call(repo, "createSoftCache");
            int ok = 0, empty = 0, failed = 0; long worst = 0, total = 0; String firstFail = null; int lowTop = Integer.MAX_VALUE, highTop = Integer.MIN_VALUE;
            // Each read now runs on a reader thread with READ_WAIT_S; one that doesn't answer ends the probe and says so, so the line always
            // prints (the blocked reader is a daemon and is left).
            java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread th = new Thread(r, "forgeward-routes-dh-read"); th.setDaemon(true); th.setPriority(Thread.MIN_PRIORITY); return th; });
            int asked = 0; String waited = null;
            for (int i = 0; i < 64; i++) {
                int x = sx + (i % 8) * 64 - 224, z = sz + (i / 8) * 64 - 224;
                long t0 = System.nanoTime();
                final Object lvl = over;
                java.util.concurrent.Future<Object> fut = reader.submit(() -> col.invoke(repo, lvl, x, z, cache));
                asked++;
                Object res;
                try { res = fut.get(READ_WAIT_S, java.util.concurrent.TimeUnit.SECONDS); }
                catch (java.util.concurrent.TimeoutException te) { waited = "read " + asked + " didn't answer in " + READ_WAIT_S + " s (DH waits for LOD data it hasn't made there); stopped"; break; }
                long dt = System.nanoTime() - t0; worst = Math.max(worst, dt); total += dt;
                boolean success = (Boolean) res.getClass().getField("success").get(res);
                Object payload = res.getClass().getField("payload").get(res);
                if (!success) { failed++; if (firstFail == null) firstFail = String.valueOf(res.getClass().getField("message").get(res)); continue; }
                Object[] pts = payload instanceof Object[] a ? a : null;
                if (pts == null || pts.length == 0) { empty++; continue; }
                ok++;
                int top = Integer.MIN_VALUE;
                for (Object p : pts) {
                    Object bs = p.getClass().getField("blockStateWrapper").get(p);
                    boolean air = bs == null || (Boolean) call(bs, "isAir");
                    if (!air) top = Math.max(top, p.getClass().getField("topYBlockPos").getInt(p));
                }
                if (top != Integer.MIN_VALUE) { lowTop = Math.min(lowTop, top); highTop = Math.max(highTop, top); }
            }
            reader.shutdown();
            int done = waited == null ? asked : asked - 1;
            String s = String.format("%d of %d columns read (%d empty, %d refused%s), mean %.1f ms, slowest %.1f ms, ground tops %s; levels [%s] (try %d)%s",
                    ok, done, empty, failed, firstFail == null ? "" : ": " + firstFail, total / Math.max(1, done) / 1e6, worst / 1e6,
                    lowTop == Integer.MAX_VALUE ? "none" : lowTop + " to " + highTop, names, tries, waited == null ? "" : "; " + waited);
            return (ok > 0 ? "answers: " : "no columns: ") + s;
        } catch (Throwable e) {
            return "probe failed: " + e.getClass().getSimpleName() + ": " + e.getMessage() + " (try " + tries + ")";
        }
    }

    private static Object field(Class<?> c, String name) throws Exception { Field f = c.getField(name); return f.get(null); }

    private static Object call(Object o, String name) throws Exception {
        Method m = null;
        for (Class<?> c = o.getClass(); c != null && m == null; c = c.getSuperclass()) for (Method x : c.getMethods()) if (x.getName().equals(name) && x.getParameterCount() == 0) { m = x; break; }
        if (m == null) for (Class<?> i : o.getClass().getInterfaces()) for (Method x : i.getMethods()) if (x.getName().equals(name) && x.getParameterCount() == 0) { m = x; break; }
        if (m == null) throw new NoSuchMethodException(name + " on " + o.getClass().getName());
        m.setAccessible(true);
        return m.invoke(o);
    }
}
