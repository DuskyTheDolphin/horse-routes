package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A coarse grid of CELL-block cells between the rider and the target, planned on its own thread. Each cell's ground comes from
 * heightmaps: the surface (MOTION_BLOCKING_NO_LEAVES, fluids included) and the ocean floor (OCEAN_FLOOR, solid only); their
 * difference is water depth. <p> It never loads or generates a chunk: - a chunk loaded now: its heightmaps copied on the server
 * thread (getChunkNow, never a load), a few per tick inside a 1 ms budget; - any other: its saved NBT through the chunk
 * storage's own async read (ChunkMap.read: I/O only, no load, no generation), on this thread. "Generated" = loaded now, or saved
 * with Status full. Nothing saved, or saved part-generated, is never crossed. Costs: the rider's own saved routes and worn paths
 * cheap, water 25x and deep water (3 or more) refused (the shore), a step of more than 6 between cells refused (a cliff). A
 * target it can't reach (ungenerated, across deep water, walled off) gets the nearest reachable cell. The line it sends back is
 * ridden by the client as any route (one width, the fine planner, the planner thread).
 */
public final class RoughPlan {
    private RoughPlan() {}

    public static final int CELL = RoughSearch.CELL, MAX_DIST = RoughSearch.MAX_DIST, MARGIN = RoughSearch.MARGIN, DEEP = RoughSearch.DEEP, CLIFF = RoughSearch.CLIFF;
    public static final double WATER_COST = RoughSearch.WATER_COST, ROUTE_COST = RoughSearch.ROUTE_COST, WORN_COST = RoughSearch.WORN_COST;
    private static final double BUDGET_NANOS = 1_000_000;   // the server thread's share per tick

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "forgeward-routes-rough"); t.setDaemon(true); return t; });

    public static boolean testOldNoPrefer;

    // ---- the planning in flight, and what the self-report counts ----
    public static volatile int inFlight;
    public static int loadsWhilePlanning;
    private static final ArrayDeque<Job> PREP = new ArrayDeque<>();
    /** Each rider's newest request (server thread). A newer one replaces it: still queued, it is answered "replaced" at once; already planning, when it ends. */
    private static final Map<UUID, Job> CURRENT = new HashMap<>();
    public static final int MAX_QUEUE = 8;
    private static final Map<String, String> ANSWERS = new java.util.LinkedHashMap<>(64, 0.75f, false) { @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > 64; } };
    public static int asked, answered;

    public static String answerOf(UUID player, int id) { return ANSWERS.get(player + ":" + id); }

    /** One request: the rider, where to, the box, and the loaded chunks' heightmaps copied so far. */
    private static final class Job {
        Edit.Areas areas = Edit.Areas.NONE;
        ServerPlayer p; ServerLevel level; String label; int id; volatile boolean replaced; double[] avoid = new double[0];
        double sx, sy, sz, tx, tz;
        int cx0, cz0, cx1, cz1, nextCx, nextCz;
        final Map<Long, long[][]> loaded = new HashMap<>();   // chunk -> {surface, ocean floor}
        Set<Long> worn; List<Route> routes;
        long mainNanos, mainMaxTick; int ticks; int loadsAtStart;
        /** 1.4.12 free cuts: the saved route this ask is a cut of (left out of the cheap routes, so its own line is no pull), and its line's
         *  length to beat; -1 = an ordinary ride to a place. */
        String cutOf; double cutAgainst = -1;
        /** 1.4.14: the leg of a cut chain this job plans (index into chain.legs), or null for a single ask. */
        CutChain chain; int leg = -1;
    }

    /**
     * 1.4.14 free cuts per leg. The legs ahead of the horse are planned one after another (one plan per rider at a time); each
     * one clearly shorter than its piece of the saved line is taken, the rest keep the saved line, and the whole is answered as
     * one line from the horse to the far end. A stop sits where two legs meet, so it is still on the line, and the ride stops
     * there as before.
     */
    private static final class CutChain {
        ServerPlayer p; int id; String label; String routeId; Route line; boolean toStart; double[] rider;
        List<double[]> legs; Route[] cuts; int at = -1; final StringBuilder said = new StringBuilder();
    }

    /**
     * 1.4.12 free cuts. A cut is offered only when it is at least CUT_MIN blocks and CUT_SHARE of the line shorter: the rough
     * line runs on 4-block cells, so a smaller gain is within its own error. "Quicker" is the ride's own test: a cut ridden
     * slower than the route's best is never learned.
     */
    public static final double CUT_MIN = 16, CUT_SHARE = 0.10;
    public static int cutsAsked, cutsOffered;

    /** A Wide route's ride asks for a cut to its far end. Refused at once (no_cut) when the route can't cut: not the rider's, not here, or a
     *  Trail. 1.4.14: a route with stops or stretches cuts leg by leg (CutChain); a leg in a locked or Trail stretch keeps its line. */
    static void requestCut(ServerPlayer p, Net.CutAsk m) {
        cutsAsked++;
        Store.Saved e = Routes.find(Store.get(p.server).of(p.getUUID()), m.routeId());
        Route line = e == null ? null : Route.decode(e.data);
        String dim = p.serverLevel().dimension().location().toString();
        String no = e == null || line == null ? "no_route" : !dim.equals(e.dim) ? "other_dim" : !Net.WIDE.equals(e.mode) ? "trail"
                : null;
        String label = e == null ? m.routeId() : e.name;
        if (no != null) { refuse(p, m.id(), label, "no_cut|" + no); return; }
        // 1.4.13: a ride may start anywhere along the route, so the cut is weighed against what is left of the saved line
        var v = p.getRootVehicle();
        double[] near = Follower.nearest(line, v.getX(), v.getY(), v.getZ());
        if (e.meta.stretches.isEmpty() && e.meta.stops.isEmpty()) {
            double[] t = line.at(m.toStart() ? 0 : line.length);
            Job j = enqueue(p, new Net.RideTo(m.id(), label, t[0], t[1], t[2], false), null, false);
            double left = m.toStart() ? near[0] : line.length - near[0];
            if (j != null) { j.cutOf = e.id; j.cutAgainst = Math.max(0, left); }
            return;
        }
        CutChain c = new CutChain();
        c.p = p; c.id = m.id(); c.label = label; c.routeId = e.id; c.line = line; c.toStart = m.toStart();
        c.rider = new double[] {v.getX(), v.getY(), v.getZ()};
        c.legs = Edit.cutLegs(e.meta, line, near[0], m.toStart());
        c.cuts = new Route[c.legs.size()];
        int free = 0; for (double[] l : c.legs) if (l[2] > 0 && Math.abs(l[1] - l[0]) > CUT_MIN) free++;
        Routes.LOG.info("[forgeward_routes] free cut for {} on \"{}\" (request {}): {} legs ahead, {} may cut", p.getGameProfile().getName(), label, m.id(), c.legs.size(), free);
        if (free == 0) { refuse(p, m.id(), label, "no_cut|no_leg"); return; }
        nextLeg(c);
    }

    /** Plan the chain's next leg that may cut and is long enough to gain CUT_MIN; with none left, answer. */
    private static void nextLeg(CutChain c) {
        while (++c.at < c.legs.size()) {
            double[] l = c.legs.get(c.at);
            if (l[2] <= 0 || Math.abs(l[1] - l[0]) <= CUT_MIN) continue;
            double[] t = c.line.at(l[1]);
            double[] from = c.at == 0 ? c.rider : c.line.at(l[0]);
            Job j = enqueue(c.p, new Net.RideTo(c.id, c.label, t[0], t[1], t[2], false), from, true);
            if (j == null) { c.said.append(" leg ").append(c.at + 1).append(": not planned;"); continue; }
            j.cutOf = c.routeId; j.cutAgainst = Math.abs(l[1] - l[0]); j.chain = c; j.leg = c.at;
            return;
        }
        finish(c);
    }

    /** All legs planned: the line from the horse to the far end, each leg its cut or its saved piece, the way it is ridden. */
    private static void finish(CutChain c) {
        List<Route> pieces = new ArrayList<>();
        int taken = 0; double saved = 0, ridden = 0;
        for (int i = 0; i < c.legs.size(); i++) {
            double[] l = c.legs.get(i);
            Route piece = c.cuts[i];
            if (piece != null) taken++;
            else piece = l[0] <= l[1] ? c.line.slice(l[0], l[1]) : c.line.slice(l[1], l[0]).reversed();
            pieces.add(piece);
            saved += Math.abs(l[1] - l[0]); ridden += piece.length;
        }
        Route out = taken == 0 ? null : Route.stitch(pieces);
        if (out != null) cutsOffered++;
        Routes.LOG.info("[forgeward_routes] free cut for {} on \"{}\" (request {}): {} of {} legs cut,{} {} blocks against the saved {}", c.p.getGameProfile().getName(), c.label, c.id,
                taken, c.legs.size(), c.said, Math.round(ridden), Math.round(saved));
        if (out != null) reply(c.p, c.id, true, c.label, "", out, false);
        else reply(c.p, c.id, false, c.label, "no_cut|not_shorter", null, false);
    }

    static void request(ServerPlayer p, Net.RideTo m) { enqueue(p, m, null, false); }

    // ---- requests (server thread) ----

    /** from: where the plan starts (null = the rider). quiet: a later leg of a cut chain, whose refusal is the chain's, not an answer. */
    private static Job enqueue(ServerPlayer p, Net.RideTo m, double[] from, boolean quiet) {
        ServerLevel l = p.serverLevel();
        var at = p.getRootVehicle();
        double fx = from == null ? at.getX() : from[0], fy = from == null ? at.getY() : from[1], fz = from == null ? at.getZ() : from[2];
        double tx = m.x(), tz = m.z();
        if (m.home()) {
            BlockPos r = p.getRespawnPosition();
            if (r == null || p.getRespawnDimension() != l.dimension()) r = l.getSharedSpawnPos();
            tx = r.getX() + 0.5; tz = r.getZ() + 0.5;
        }
        asked++;
        double d = Math.hypot(tx - fx, tz - fz);
        if (d > MAX_DIST) { if (quiet) Routes.LOG.info("[forgeward_routes] rough plan for {}: a leg of \"{}\" is too far ({})", p.getGameProfile().getName(), m.label(), Math.round(d)); else refuse(p, m.id(), m.label(), "too_far|" + Math.round(d)); return null; }
        Job old = CURRENT.get(p.getUUID());
        if (old != null) {
            if (PREP.remove(old)) { inFlight--; CURRENT.remove(p.getUUID()); refuse(p, old.id, old.label, "replaced"); }
            else old.replaced = true;   // planning now: answered "replaced" when it ends
        }
        if (inFlight >= MAX_QUEUE) { if (quiet) Routes.LOG.info("[forgeward_routes] rough plan for {}: a leg of \"{}\" waits for none (planner busy)", p.getGameProfile().getName(), m.label()); else refuse(p, m.id(), m.label(), "busy"); return null; }
        Job j = new Job();
        j.p = p; j.level = l; j.label = m.label(); j.id = m.id(); j.avoid = m.avoid();
        j.areas = Store.get(l.getServer()).areasFor(p.getUUID().toString(), l.dimension().location().toString(), null);
        j.sx = fx; j.sy = fy; j.sz = fz; j.tx = tx; j.tz = tz;
        int[] box = RoughSearch.box(j.sx, j.sz, tx, tz);
        j.cx0 = box[0]; j.cz0 = box[1]; j.cx1 = box[2]; j.cz1 = box[3];
        j.nextCx = j.cx0; j.nextCz = j.cz0;
        j.loadsAtStart = loadsWhilePlanning;
        inFlight++;
        CURRENT.put(p.getUUID(), j);
        PREP.add(j);
        return j;
    }

    /** No plan for this request: answer it at once and say so. */
    private static void refuse(ServerPlayer p, int id, String label, String why) {
        answered++;
        ANSWERS.put(p.getUUID() + ":" + id, String.format(java.util.Locale.ROOT, "-1 -1 0 -1 %s", why.split("\\|")[0]));
        Routes.LOG.info("[forgeward_routes] rough plan for {} to {} (request {}): no plan: {}", p.getGameProfile().getName(), label, id, why);
        reply(p, id, false, label, why, null, false);
    }

    /** Server tick: copies loaded chunks' heightmaps for the job at the head of the queue, 1 ms at most; then hands it to the planner thread. */
    static void tick(MinecraftServer s) {
        Job j = PREP.peek();
        if (j == null) return;
        long t0 = System.nanoTime();
        if (j.routes == null) {   // its first tick at the head: the rider's routes and the worn paths, copied here so a replaced request costs nothing
            j.worn = new HashSet<>(Wear.get(j.level).worn.keySet());
            j.routes = new ArrayList<>();
            String dim = j.level.dimension().location().toString();
            if (!testOldNoPrefer) for (Store.Saved sv : Store.get(j.p.server).of(j.p.getUUID())) if (dim.equals(sv.dim) && !sv.id.equals(j.cutOf)) { Route r = Route.decode(sv.data); if (r != null) j.routes.add(r); }
        }
        while (j.nextCx <= j.cx1 && System.nanoTime() - t0 < BUDGET_NANOS) {
            LevelChunk c = j.level.getChunkSource().getChunkNow(j.nextCx, j.nextCz);   // never loads
            if (c != null) j.loaded.put(ChunkPos.asLong(j.nextCx, j.nextCz), new long[][] {
                    c.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).getRawData().clone(),
                    c.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).getRawData().clone()});
            if (++j.nextCz > j.cz1) { j.nextCz = j.cz0; j.nextCx++; }
        }
        long dt = System.nanoTime() - t0;
        j.mainNanos += dt; j.mainMaxTick = Math.max(j.mainMaxTick, dt); j.ticks++;
        if (j.nextCx <= j.cx1) return;
        PREP.poll();
        EXEC.submit(() -> run(j));
    }

    // ---- the plan (its own thread) ----

    /** The server's chunk storage, read through its own async read (I/O only: no load, no generation). */
    private static RoughSearch.Ground ground(ServerLevel l, Map<Long, long[][]> loaded) {
        return new RoughSearch.Ground((cx, cz) -> l.getChunkSource().chunkMap.read(new ChunkPos(cx, cz)).join().orElse(null), loaded, l.getMinBuildHeight(), l.getHeight());
    }

    private static void run(Job j) {
        long t0 = System.nanoTime();
        String why = null; boolean nearest = false; Route line = null; int expanded = 0, wet = 0;
        RoughSearch.Ground g = ground(j.level, j.loaded);
        g.areas = j.areas;
        g.avoid = j.avoid;
        try {
            RoughSearch.Result r = RoughSearch.solve(g, j.routes, j.worn, testOldNoPrefer, j.sx, j.sy, j.sz, j.tx, j.tz, new int[] {j.cx0, j.cz0, j.cx1, j.cz1});
            line = r.line; why = r.why; nearest = r.nearest; expanded = r.expanded; wet = r.wetBlocks;
        } catch (Throwable t) {
            why = "error";
            Routes.LOG.warn("[forgeward_routes] rough plan failed: {}", t.toString());
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        final Route out = line; final String w = why; final boolean near = nearest; final int ex = expanded, wb = wet, reads = g.nbtReads, copies = j.loaded.size(), ungen = g.ungen.size();
        j.level.getServer().execute(() -> {
            inFlight--;
            CURRENT.remove(j.p.getUUID(), j);
            answered++;
            int loads = loadsWhilePlanning - j.loadsAtStart;
            boolean repl = j.replaced;
            String said = repl ? "replaced" : out != null ? (near ? "nearest" : "go") : w;
            ANSWERS.put(j.p.getUUID() + ":" + j.id, String.format(java.util.Locale.ROOT, "%.3f %.3f %d %.1f %s %d", j.mainNanos / 1e6, j.mainMaxTick / 1e6, loads, ms, said, wb));
            Routes.LOG.info("[forgeward_routes] rough plan for {} to {} (request {}): {}, {} blocks as the crow flies, line {} blocks (" + wb + " over water), cells expanded {},chunks read from storage {} (loaded copies {}, not generated {}), planner thread {} ms, server thread {} ms in {} ticks (max {} ms a tick), chunk loads while planning {}",
                    j.p.getGameProfile().getName(), j.label, j.id, repl ? "replaced by a newer request" : out != null ? (near ? "the nearest reachable point" : "ok") : "no line (" + w + ")", Math.round(Math.hypot(j.tx - j.sx, j.tz - j.sz)),
                    out == null ? 0 : Math.round(out.length), ex, reads, copies, ungen, String.format("%.1f", ms), String.format("%.2f", j.mainNanos / 1e6), j.ticks, String.format("%.2f", j.mainMaxTick / 1e6), loads);
            lastServerMs = j.mainNanos / 1e6; lastServerMaxTick = j.mainMaxTick / 1e6; lastLoads = loads; lastPlanMs = ms;
            if (repl) reply(j.p, j.id, false, j.label, "replaced", null, false);
            else if (j.chain != null) {
                // 1.4.14: one leg of a cut chain: kept when clearly shorter than its piece of the saved line, then the next leg.
                double gain = out == null ? 0 : j.cutAgainst - out.length, need = Math.max(CUT_MIN, CUT_SHARE * j.cutAgainst);
                boolean take = out != null && !near && gain >= need;
                if (take) j.chain.cuts[j.leg] = out;
                j.chain.said.append(" leg ").append(j.leg + 1).append(take ? ": " + Math.round(out.length) + " for " + Math.round(j.cutAgainst)
                        : ": none (" + (out == null ? w : near ? "can't reach its end" : Math.round(gain) + " shorter") + ")").append(';');
                nextLeg(j.chain);
            }
            else if (j.cutAgainst >= 0) {
                // 1.4.12 free cuts: offered only when it reaches the far end and is clearly shorter than the saved line.
                double gain = out == null ? 0 : j.cutAgainst - out.length, need = Math.max(CUT_MIN, CUT_SHARE * j.cutAgainst);
                boolean take = out != null && !near && gain >= need;
                if (take) cutsOffered++;
                Routes.LOG.info("[forgeward_routes] free cut for {} on \"{}\" (request {}): {}", j.p.getGameProfile().getName(), j.label, j.id,
                        take ? "offered, " + Math.round(out.length) + " blocks against the saved " + Math.round(j.cutAgainst)
                             : "none (" + (out == null ? "no line: " + w : near ? "it can't reach the far end" : Math.round(gain) + " blocks shorter, under " + Math.round(need)) + ")");
                if (take) reply(j.p, j.id, true, j.label, "", out, false);
                else reply(j.p, j.id, false, j.label, "no_cut|" + (out == null ? w : near ? "nearest" : "not_shorter"), null, false);
            }
            else reply(j.p, j.id, out != null, j.label, out == null ? w : "", out, near);
        });
    }

    public static volatile double lastServerMs = -1, lastServerMaxTick = -1, lastPlanMs = -1;
    public static volatile int lastLoads = -1;

    private static void reply(ServerPlayer p, int id, boolean ok, String label, String why, Route line, boolean nearest) {
        if (p.connection == null || !p.connection.hasChannel(Net.RoughLine.TYPE)) return;
        net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(p, new Net.RoughLine(id, ok, label, why == null ? "" : why, line == null ? new byte[0] : line.encode(), nearest));
    }

    /** Server started: the spawn chunk (loaded: its copy) reads generated; a chunk 200000 out (nothing saved) reads not. Never loads either. */
    static void selfCheck(MinecraftServer s) {
        ServerLevel l = s.overworld();
        BlockPos sp = l.getSharedSpawnPos();
        LevelChunk c = l.getChunkSource().getChunkNow(sp.getX() >> 4, sp.getZ() >> 4);
        Map<Long, long[][]> loaded = new HashMap<>();
        if (c != null) loaded.put(ChunkPos.asLong(sp.getX() >> 4, sp.getZ() >> 4), new long[][] {
                c.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).getRawData().clone(),
                c.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).getRawData().clone()});
        int before = loadsWhilePlanning;
        inFlight++;
        EXEC.submit(() -> {
            RoughSearch.Ground g = ground(l, loaded);
            boolean spawnGen = g.generated(sp.getX() >> 4, sp.getZ() >> 4), farGen = g.generated((sp.getX() + 200000) >> 4, sp.getZ() >> 4);
            double[] cl = RoughSearch.cell(g, Mth.floor(sp.getX() / (double) CELL), Mth.floor(sp.getZ() / (double) CELL));
            l.getServer().execute(() -> {
                inFlight--;
                String r = spawnGen && !farGen && cl != null ? "ok" : "FAILED";
                Routes.LOG.info("[forgeward_routes] rough plan ready: generated = a loaded chunk or one saved with Status full, read through the chunk storage (never a load); check {} (spawn chunk generated {}, a chunk 200000 out generated {}, spawn's cell ground {} up {} deep {}), chunk loads during the check {}; cells {} blocks, routes x{} worn x{} water x{}, deep water from {}, a cliff past {}, {} blocks at most; every request answered (one per rider, a newer one replaces it, up to {} queued, no limit shared with saves); free cuts on Wide routes offered when {} blocks and {}% shorter",
                        r, spawnGen, farGen, cl == null ? "none" : "at", cl == null ? 0 : (int) cl[2] - sp.getY(), cl == null ? 0 : (int) cl[3], loadsWhilePlanning - before, CELL, ROUTE_COST, WORN_COST, WATER_COST, DEEP, CLIFF, MAX_DIST, MAX_QUEUE, Math.round(CUT_MIN), Math.round(CUT_SHARE * 100));
            });
        });
    }
}
