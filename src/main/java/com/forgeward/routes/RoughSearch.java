package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * No NeoForge, no level: chunks come from a reader (the server's chunk storage, or a region file), and loaded chunks' heightmaps
 * from a map copied on the server thread.
 */
public final class RoughSearch {
    private RoughSearch() {}

    public static final int CELL = 4, MAX_DIST = 2000, MARGIN = 96, MAX_EXPAND = 300_000, DEEP = 3, CLIFF = 6;
    public static final double WATER_COST = 25, ROUTE_COST = 0.5, WORN_COST = 0.7, SLOPE_COST = 1.5;

    /** A chunk's saved NBT, or null when nothing is saved there. Never loads or generates. */
    public interface Saved { CompoundTag read(int cx, int cz) throws Exception; }

    public static final class Ground {
        final Saved saved; final Map<Long, long[][]> loaded; final Map<Long, long[][]> read = new HashMap<>(); public final Set<Long> ungen = new HashSet<>();
        final int bits, perLong, minY; final long mask; public int nbtReads;
        public Edit.Areas areas = Edit.Areas.NONE;
        /** 1.3.2 PS: circles {x, z, r} this request keeps out of (a re-ask after a stuck spot), and the cells it kept out of. */
        public double[] avoid = new double[0]; public int avoided;
        boolean avoids(double x, double z) { for (int i = 0; i + 2 < avoid.length; i += 3) if (Math.hypot(x - avoid[i], z - avoid[i + 1]) <= avoid[i + 2]) return true; return false; }
        public Ground(Saved saved, Map<Long, long[][]> loaded, int minY, int height) {
            this.saved = saved; this.loaded = loaded; this.minY = minY;
            bits = Mth.ceillog2(height + 1); perLong = 64 / bits; mask = (1L << bits) - 1;
        }
        /** {surface, ocean floor} heightmaps of a generated chunk, or null (not generated, or not saved whole). Never loads. */
        long[][] chunk(int cx, int cz) {
            long k = ChunkPos.asLong(cx, cz);
            long[][] h = loaded.get(k);
            if (h != null) return h;
            if (ungen.contains(k)) return null;
            h = read.get(k);
            if (h != null) return h;
            nbtReads++;
            CompoundTag c;
            try { c = saved.read(cx, cz); } catch (Exception e) { c = null; }
            String st = c == null ? "" : c.getString("Status");
            CompoundTag hm = c == null ? null : c.getCompound("Heightmaps");
            if (c == null || !(st.equals("minecraft:full") || st.equals("full")) || hm == null || !hm.contains("MOTION_BLOCKING_NO_LEAVES") || !hm.contains("OCEAN_FLOOR")) { ungen.add(k); return null; }
            h = new long[][] {hm.getLongArray("MOTION_BLOCKING_NO_LEAVES"), hm.getLongArray("OCEAN_FLOOR")};
            read.put(k, h);
            return h;
        }
        int at(long[] data, int lx, int lz) {
            int i = lx + lz * 16, w = i / perLong, o = (i % perLong) * bits;
            if (w >= data.length) return Integer.MIN_VALUE;
            return (int) ((data[w] >>> o) & mask) + minY;
        }
        /** Generated (loaded now, or saved whole)? Reads the chunk if it has to. */
        public boolean generated(int cx, int cz) { return chunk(cx, cz) != null; }
    }

    /** A cell's chosen column: {x, z, standing y, water depth}, the dry column nearest its centre, else the shallowest. null = not generated. */
    public static double[] cell(Ground g, int ix, int iz) {
        int bx = ix * CELL, bz = iz * CELL;
        double[] best = null; double bestScore = 1e18;
        for (int dx = 0; dx < CELL; dx++) for (int dz = 0; dz < CELL; dz++) {
            int x = bx + dx, z = bz + dz;
            if (g.areas.holds(x, z)) return null;
            long[][] h = g.chunk(x >> 4, z >> 4);
            if (h == null) return null;
            int surf = g.at(h[0], x & 15, z & 15), floor = g.at(h[1], x & 15, z & 15);
            if (surf == Integer.MIN_VALUE || floor == Integer.MIN_VALUE) return null;
            int depth = Math.max(0, surf - floor);
            double score = depth * 100 + Math.hypot(dx - (CELL - 1) / 2.0, dz - (CELL - 1) / 2.0);
            if (score < bestScore) { bestScore = score; best = new double[] {x + 0.5, z + 0.5, surf, depth}; }
        }
        return best;
    }

    public static final double AVOID_FREE = 3;
    public static boolean testOldAvoid;

    public static boolean testOldBetween;

    /** The columns a step crosses between two cells' chosen columns, one a block: {share of them over water, deepest}. Unread columns count dry. */
    static double[] between(Ground g, double[] a, double[] b) {
        double len = Math.hypot(b[0] - a[0], b[1] - a[1]);
        int n = (int) Math.floor(len), wet = 0, seen = 0; double deep = 0;
        for (int i = 1; i < n; i++) {
            double t = i / len; int x = (int) Math.floor(a[0] + (b[0] - a[0]) * t), z = (int) Math.floor(a[1] + (b[1] - a[1]) * t);
            long[][] h = g.chunk(x >> 4, z >> 4);
            if (h == null) continue;
            int surf = g.at(h[0], x & 15, z & 15), floor = g.at(h[1], x & 15, z & 15);
            if (surf == Integer.MIN_VALUE || floor == Integer.MIN_VALUE) continue;
            seen++;
            int d = Math.max(0, surf - floor);
            if (d > 0) { wet++; deep = Math.max(deep, d); }
        }
        return new double[] {seen == 0 ? 0 : wet / (double) seen, deep};
    }

    /** Water depth over the ground at one column (surface less ocean floor), or -1 if not generated. Offline reads. */
    public static int depthAt(Ground g, int x, int z) {
        long[][] h = g.chunk(x >> 4, z >> 4);
        if (h == null) return -1;
        int surf = g.at(h[0], x & 15, z & 15), floor = g.at(h[1], x & 15, z & 15);
        return surf == Integer.MIN_VALUE || floor == Integer.MIN_VALUE ? -1 : Math.max(0, surf - floor);
    }

    static long key(int ix, int iz) { return ((long) ix << 32) | (iz & 0xffffffffL); }

    public static final class Result { public Route line; public String why; public boolean nearest; public int expanded; public int wetBlocks; }

    /** The chunk box a plan from (sx, sz) to (tx, tz) may use: {cx0, cz0, cx1, cz1}. */
    public static int[] box(double sx, double sz, double tx, double tz) {
        return new int[] {(Mth.floor(Math.min(sx, tx)) - MARGIN) >> 4, (Mth.floor(Math.min(sz, tz)) - MARGIN) >> 4, (Mth.floor(Math.max(sx, tx)) + MARGIN) >> 4, (Mth.floor(Math.max(sz, tz)) + MARGIN) >> 4};
    }

    /** The rough way: A* over CELL-block cells inside the box (chunks), routes and worn paths cheap, water dear, deep water and cliffs refused. */
    public static Result solve(Ground g, List<Route> routes, Set<Long> worn, boolean noPrefer, double sx, double sy, double sz, double tx, double tz, int[] box) {
        return solve(g, routes, worn, noPrefer, false, sx, sy, sz, tx, tz, box);
    }

    /** dry: any water refused, not only deep (offline only: is there a way round a crossing, and how much longer). */
    public static Result solve(Ground g, List<Route> routes, Set<Long> worn, boolean noPrefer, boolean dry, double sx, double sy, double sz, double tx, double tz, int[] box) {
        Result res = new Result();
        Set<Long> cheapRoute = new HashSet<>(), cheapWorn = new HashSet<>();
        if (!noPrefer) for (Route r : routes) for (double a = 0; a <= r.length; a += 1) { double[] q = r.at(a); cheapRoute.add(key(Mth.floor(q[0] / CELL), Mth.floor(q[2] / CELL))); }
        if (!noPrefer) for (long k : worn) { BlockPos b = BlockPos.of(k); cheapWorn.add(key(b.getX() >> 2, b.getZ() >> 2)); }
        int six = Mth.floor(sx / CELL), siz = Mth.floor(sz / CELL), tix = Mth.floor(tx / CELL), tiz = Mth.floor(tz / CELL);
        int ix0 = (box[0] * 16) / CELL, ix1 = (box[2] * 16 + 15) / CELL, iz0 = (box[1] * 16) / CELL, iz1 = (box[3] * 16 + 15) / CELL;
        Map<Long, double[]> cells = new HashMap<>();
        Map<Long, double[]> best = new HashMap<>();   // key -> {g, parent key bits}
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        double[] sc = cell(g, six, siz);
        if (sc == null) { res.why = "start_ungenerated"; return res; }
        cells.put(key(six, siz), sc);
        best.put(key(six, siz), new double[] {0, Double.longBitsToDouble(Long.MIN_VALUE)});
        open.add(new double[] {0, Double.longBitsToDouble(key(six, siz))});
        long goal = key(tix, tiz), reach = key(six, siz);
        double reachD = Math.hypot(six - tix, siz - tiz);
        boolean found = false;
        int expanded = 0;
        while (!open.isEmpty() && expanded < MAX_EXPAND) {
            double[] o = open.poll();
            long k = Double.doubleToRawLongBits(o[1]);
            double gk = best.get(k)[0];
            if (o[0] > gk + Math.hypot((int) (k >> 32) - tix, (int) k - tiz) * CELL * ROUTE_COST + 1e-6) continue;   // stale
            expanded++;
            int ix = (int) (k >> 32), iz = (int) k;
            double dk = Math.hypot(ix - tix, iz - tiz);
            if (dk < reachD) { reachD = dk; reach = k; }
            if (k == goal) { found = true; break; }
            double[] here = cells.get(k);
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = ix + dx, nz = iz + dz;
                if (nx < ix0 || nx > ix1 || nz < iz0 || nz > iz1) continue;
                long nk = key(nx, nz);
                double[] c = cells.get(nk);
                if (c == null && !cells.containsKey(nk)) { c = cell(g, nx, nz); cells.put(nk, c); }
                if (c == null) continue;                                   // not generated: never crossed
                if (!testOldAvoid && g.avoid.length > 0 && Math.hypot(c[0] - sx, c[1] - sz) > AVOID_FREE && g.avoids(c[0], c[1])) { g.avoided++; continue; }   // 1.3.2 PS
                if (c[3] >= DEEP || dry && c[3] > 0) continue;            // deep water: the shore
                double rise = c[2] - here[2];
                if (Math.abs(rise) > CLIFF) continue;                      // a cliff
                double len = Math.hypot(c[0] - here[0], c[1] - here[1]);
                // The columns the step crosses count too: deep water between refuses the step, shallow costs water for its share.
                double wetShare = 0;
                if (!testOldBetween) { double[] w = between(g, here, c); if (w[1] >= DEEP || dry && w[0] > 0) continue; wetShare = w[0]; }
                double mult = c[3] > 0 ? WATER_COST : wetShare > 0 ? 1 + wetShare * (WATER_COST - 1) : cheapRoute.contains(nk) ? ROUTE_COST : cheapWorn.contains(nk) ? WORN_COST : 1;
                double cost = gk + len * mult + Math.abs(rise) * SLOPE_COST;
                double[] b = best.get(nk);
                if (b != null && b[0] <= cost) continue;
                best.put(nk, new double[] {cost, Double.longBitsToDouble(k)});
                open.add(new double[] {cost + Math.hypot(nx - tix, nz - tiz) * CELL * ROUTE_COST, Double.longBitsToDouble(nk)});
            }
        }
        res.expanded = expanded;
        long end = found ? goal : reach;
        res.nearest = !found;
        if (end == key(six, siz)) { res.why = found ? "here" : "no_way"; return res; }
        List<double[]> pts = new ArrayList<>();
        for (long k = end; k != Long.MIN_VALUE; ) { pts.add(cells.get(k)); k = Double.doubleToRawLongBits(best.get(k)[1]); }
        java.util.Collections.reverse(pts);
        int n = pts.size() + 1;
        double[] x = new double[n], y = new double[n], z = new double[n];
        x[0] = sx; y[0] = sy; z[0] = sz;
        for (int i = 1; i < n; i++) { double[] q = pts.get(i - 1); x[i] = q[0]; y[i] = q[2]; z[i] = q[1]; }
        if (found) { x[n - 1] = tx; z[n - 1] = tz; }
        // 1.3.8: blocks of the line over water, a block at a time along it.
        for (int i = 1; i < n; i++) {
            double len = Math.hypot(x[i] - x[i - 1], z[i] - z[i - 1]);
            for (int k = 0; k < Math.max(1, (int) Math.floor(len)); k++) {
                double t = len < 1e-6 ? 0 : k / len;
                if (depthAt(g, (int) Math.floor(x[i - 1] + (x[i] - x[i - 1]) * t), (int) Math.floor(z[i - 1] + (z[i] - z[i - 1]) * t)) > 0) res.wetBlocks++;
            }
        }
        res.line = new Route(x, y, z, new byte[n]).simplified(1.5);
        return res;
    }
}
