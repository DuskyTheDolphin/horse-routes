package com.forgeward.routes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Version 2 footing: a route is a corridor, and inside it the horse picks its own footing. The planner works on a half-block
 * grid inside the corridor, a short way ahead (H blocks of route). A node is where the horse's centre could be: its footprint
 * (the horse's width) must stand on something within reach, with room for horse and rider above. Moves between nodes are a walk
 * (a rise up to the horse's step height), a jump (a rise up to what this horse clears), a hop over a narrow gap, or a safe drop.
 * It never steps off a drop that would hurt (the horse's own safe fall distance; the rider takes the horse's damage).
 */
public final class Footing {
    private Footing() {}

    // ---- what a Probe reports for one block: kind | collision top in sixteenths << 4 ----
    public static final int AIR = 0, SOLID = 1, BARRIER = 2, LEAVES = 3, WATER = 4, HARM = 5, UNLOADED = 6, TREE = 7, LOG = 8;
    public static final int CROP = 9, FARM = 10, PATH = 11;
    /** 1.3.1 Landing's narrow solid (collision under 0.5 across: bamboo, lanterns, rods, chains, pots, candles): in the way as a barrier is; 1.3.5 keeps
     * it apart so a horse standing with one in its footprint's blocks (not on its stalk: the stalk is narrower than the block) can plan out. */
    public static final int THIN = 12;
    /**
     * 1.3.5: on a TREE or LOG code, a tree part under 0.5 across (a narrow Dynamic Trees branch): in the start-cell escape as a
     * narrow solid is; read everywhere else exactly as the tree part it is.
     */
    public static final int NARROW = 1 << 11;
    static boolean narrowPart(int b) { int k = kind(b); return k == THIN || (k == TREE || k == LOG) && (b & NARROW) != 0; }

    public static boolean testOldTrees, testOldSmooth, testOldWide, testOldBend, testOldLimit;
    public static boolean testOldRails;

    public interface Probe {
        int at(int x, int y, int z);
        default long seq() { return -1; }
    }

    public static int kind(int c) { return c & 15; }
    public static double top(int c) { return ((c >> 4) & 63) / 16.0; }
    public static final int WET = 1 << 10;
    public static boolean wet(int c) { return (c & WET) != 0; }
    public static int code(int kind, double top) { return kind | (Math.max(0, Math.min(32, (int) Math.round(top * 16))) << 4); }

    /**
     * The shared block rules, by registry name. collisionTop: the block's collision height (0 = none). water/lava: its fluid. The client
     * gives the real collision shape; the offline harness estimates it from the name and properties (see FootingRun).
     */
    public static int classify(String id, double collisionTop, double waterHeight, boolean lava) {
        String n = id;
        if (lava || harmful(n)) return code(HARM, 0);
        if (barrier(n)) return code(BARRIER, Math.max(1.5, collisionTop));
        if (n.contains("leaves") || n.contains("leaf_pile")) return code(LEAVES, collisionTop);
        if (crop(n)) return code(CROP, 0);
        int wl = waterHeight > 0 ? WET : 0;
        if (n.endsWith("farmland")) return code(FARM, collisionTop) | wl;
        if (path(n)) return code(PATH, collisionTop) | wl;
        if (collisionTop > 0.01) return code(!tree(n) ? SOLID : log(n) ? LOG : TREE, collisionTop) | wl;
        if (waterHeight > 0) return code(WATER, waterHeight);
        return code(AIR, 0);
    }

    /** Blocks that hurt to stand in or on. */
    public static boolean harmful(String n) {
        return n.endsWith(":magma_block") || n.endsWith("campfire") || n.endsWith(":fire") || n.endsWith(":soul_fire") || n.endsWith(":cactus")
                || n.endsWith(":sweet_berry_bush") || n.endsWith(":powder_snow") || n.endsWith(":wither_rose") || n.endsWith(":pointed_dripstone")
                || n.endsWith(":lava") || n.contains("thorn");
    }

    /** Crop plants by name: vanilla's. Anything else grown on farmland is caught by the farmland under it. */
    public static boolean crop(String n) {
        return n.endsWith(":wheat") || n.endsWith(":carrots") || n.endsWith(":potatoes") || n.endsWith(":beetroots") || n.endsWith(":melon_stem")
                || n.endsWith(":pumpkin_stem") || n.endsWith(":attached_melon_stem") || n.endsWith(":attached_pumpkin_stem") || n.endsWith(":torchflower_crop")
                || n.endsWith(":pitcher_crop") || n.endsWith(":nether_wart");
    }

    /** Path and road blocks: always allowed. A worn path is vanilla's dirt_path. */
    public static boolean path(String n) { return n.endsWith(":dirt_path") || n.endsWith("_path") && !n.contains("pathfind") || n.contains("road"); }

    /** The wood of a tree: Dynamic Trees' branches and trunk shells, never footing, and logs, footing only where the recording itself rode across them. Surface roots are ground. */
    public static boolean tree(String n) { return log(n) || n.contains("branch") || n.contains("trunk"); }

    private static boolean log(String n) { return n.contains("_log") || n.endsWith("_wood") || n.endsWith("_stem"); }

    public static boolean testOldThinTop;
    public static boolean testOldLeafName;

    public static boolean testOldShell;
    /**
     * Both cache an empty collision at startup (no dynamicShape) while a horse hits the real one. The pack's other invisible
     * blocks were checked in their jars: their collision doesn't depend on the world round them.
     */
    public static final java.util.Set<String> INVISIBLE_WALLS = java.util.Set.of("dynamictrees:trunk_shell", "struts:girder_strut_structure");
    public static boolean invisibleWall(String id) { return INVISIBLE_WALLS.contains(id); }

    /** Things a horse can't stand on and goes round: fences (gates too), walls, panes, bars. */
    public static boolean barrier(String n) {
        if (n.contains("fence")) return true;
        if (n.endsWith("_wall") && !n.contains("torch") && !n.contains("sign") && !n.contains("banner") && !n.contains("head") && !n.contains("skull") && !n.contains("fan")) return true;
        return n.contains("glass_pane") || n.endsWith(":iron_bars") || n.contains("_bars");
    }

    // ---- the horse ----
    public static final class Horse {
        public double half = 0.7;        // half the horse's width
        public double step = 1.0;        // STEP_HEIGHT
        public double clear = 2.0;       // the highest rise this horse's full jump clears
        public double safeDrop = 3.0;    // SAFE_FALL_DISTANCE
        public double body = 2.7;        // horse and rider, from its feet
        public double jumpPower = 0.7;   // JUMP_STRENGTH at full charge, with the block's jump factor and any boost

        public Horse withJump(double power) { jumpPower = power; clear = Math.max(step, jumpHeight(power) - 0.2); return this; }
        /** 1.3.5: this horse with its rider ducked (the body without the rider's room), for planning out from under cover. */
        Horse ducked() { Horse d = new Horse(); d.half = half; d.step = step; d.clear = clear; d.safeDrop = safeDrop; d.body = body - RIDER; d.jumpPower = jumpPower; return d; }
    }

    /**
     * 1.3.2: a ridden horse's jump loses 0.96 of its upward speed a tick in flight, not vanilla's 0.98. Read with javap: vanilla
     * 1.21.1's LivingEntity.travel steps (vy - gravity) x 0.98 after the move, AbstractHorse.executeRidersJump sets vy to
     * getJumpPower(scale) (JUMP_STRENGTH x scale x the block's jump factor + boost) on the tick before that move, and Icy's
     * BhJumpHeight.blocks is that same 0.08 / 0.98 model; none of Icy's mixins touch the jump or the air step
     * (LivingEntityMixin, EntityMixin, VehicleStepMixin, Stabilizer only on a stabilizer's descent). Drag 0.96 (0.98 twice) fits
     * all three within 0.03 (2.89, 4.01, 7.17): where the second 0.98 comes from isn't found; the model takes the measured drag,
     * and every landing line still prints planned against measured top. FLIGHT_DRAG is used for height and flight alike.
     */
    public static final double FLIGHT_DRAG = 0.96;

    /** 1.3.2 JG/JR (Replay): a gap hop's release this far before the horse's front reaches the edge. */
    public static final double HOP_TARGET = 0.2;

    /**
     * Against 26 measured hops that landed on their rise the old flight ran long on nearly all of them. Footing.flight (obstacle
     * take-offs, the planner's water crossings) keeps its model: these measurements are gap hops only.
     */
    public static final double HOP_SPEED = 0.75;

    /** 1.3.7 (measure only): how far a jump of this power at this speed flies before it comes down through this rise, carrying carry of the
     *  speed (flight: 1; the hop model: HOP_SPEED); NaN if it never reaches it. For the landing line's model against measured flight. */
    public static double reach(double power, double vh, double push, double carry, double rise) {
        double y = 0, x = 0, vy = power, vx = carry * vh + push;
        for (int t = 0; t < 80; t++) { double px = x; y += vy; x += vx; vy = (vy - 0.08) * FLIGHT_DRAG; vx = vx * 0.91 + vh * 0.06; if (vy < 0 && y < rise + 0.05) return px; }
        return Double.NaN;
    }
    public static boolean testOldHopFlight;

    public static int hopCharge(Horse h, double rise, double gap, double speed, int full) {
        double need = HOP_TARGET + gap + h.half * 2, carry = testOldHopFlight ? 1 : HOP_SPEED;
        int crosses = -1;
        for (int k = 1; k <= 9; k++) {
            float s = chargeScale(k);
            double p = h.jumpPower * s;
            // flight's own steps, run until it comes down through the landing's height (flight() stops 1 under the take-off)
            double y = 0, x = 0, vy = p, vx = carry * speed + 0.4 * s, land = Double.NaN;
            for (int t = 0; t < 80; t++) {
                double px = x;
                y += vy; x += vx;
                vy = (vy - 0.08) * FLIGHT_DRAG;
                vx = vx * 0.91 + speed * 0.06;
                if (vy < 0 && y < rise + 0.05) { land = px; break; }
            }
            if (Double.isNaN(land) || land < need) continue;
            if (crosses < 0) crosses = k;
            if (jumpHeight(p) - rise <= h.safeDrop) return k;
        }
        return crosses > 0 ? crosses : full;
    }

    /** The height a jump of this initial upward speed reaches: gravity 0.08, FLIGHT_DRAG. */
    public static double jumpHeight(double v) {
        double h = 0;
        for (int t = 0; t < 60 && v > 0; t++) { h += v; v = (v - 0.08) * FLIGHT_DRAG; }
        return h;
    }

    /**
     * Height and distance per tick after take-off: {dx, y} with dx along the heading. vh = the horse's speed in blocks a tick when it
     * leaves; a ridden jump adds 0.4 x the charge forward (AbstractHorse.executeRidersJump), and air drag takes 9% a tick while the rider's
     * input keeps a little of the pace.
     */
    public static double[][] flight(double power, double vh) { return flight(power, vh, 0.4); }

    /** As flight, with the forward push vanilla adds at take-off (0.4 x the charge scale, AbstractHorse.executeRidersJump). */
    public static double[][] flight(double power, double vh, double push) {
        List<double[]> out = new ArrayList<>();
        double y = 0, x = 0, vy = power, vx = vh + push;
        for (int t = 0; t < 40; t++) {
            y += vy; x += vx;
            vy = (vy - 0.08) * FLIGHT_DRAG;
            vx = vx * 0.91 + vh * 0.06;
            out.add(new double[] {x, y});
            if (y < -1) break;
        }
        return out.toArray(new double[0][]);
    }

    /**
     * Where to leave the ground for a rise ahead: {fromFace, lastFromFace}, the horse's front this far before the face at take-off.
     * fromFace = the earliest point it's high enough when its front gets there; lastFromFace = the latest from which the whole body is still
     * above the rise when it's over. NaN when this horse can't clear it.
     */
    public static double[] takeOff(Horse h, double rise, double vh) { return takeOff(h, h.jumpPower, rise, vh); }

    /** As takeOff, for a jump of this power (1.3.0 S5: a charge sized to the jump). */
    public static double[] takeOff(Horse h, double power, double rise, double vh) {
        double[][] f = flight(power, vh);
        double need = rise + 0.05, first = Double.NaN, last = Double.NaN;
        for (double[] p : f) if (p[1] >= need) { if (Double.isNaN(first)) first = p[0]; last = p[0]; }
        if (Double.isNaN(first)) return new double[] {Double.NaN, Double.NaN};
        return new double[] {first, Math.max(first, last - h.half * 2)};
    }

    /** The goal sits on the corridor, so a landing near the line is the cheap one. */
    public static double SWIM_AHEAD = 48;
    public static boolean testOldSwimReach;
    public static void swimAsk(Ask a) { if (!testOldSwimReach) a.ahead = Math.max(a.ahead, SWIM_AHEAD); }

    /**
     * The client marks a column changed on every block change it sees (mixin.ClientLevelMixin); a column cached before its last
     * change is read again.
     */
    public static boolean testOldCache;
    private static long changeSeq;
    private static final java.util.LinkedHashMap<Long, Long> CHANGED = new java.util.LinkedHashMap<>(256, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Long> e) { return size() > 8192; }
    };
    public static synchronized void columnChanged(int x, int z) { CHANGED.put(((long) x << 32) ^ (z & 0xffffffffL), ++changeSeq); }
    static synchronized long changedAt(long k) { Long v = CHANGED.get(k); return v == null ? 0 : v; }
    static synchronized long seqNow() { return changeSeq; }

    public static float chargeScale(int keyTicks) {
        int t = keyTicks - 1;
        float s = t < 10 ? t * 0.1f : 0.8f + 2.0f / (t - 9) * 0.1f;
        int n = (int) Math.floor(s * 100.0f);
        return n >= 90 ? 1.0f : 0.4f + 0.4f * n / 90.0f;
    }

    /** Slack under run-up + take-off before a face counts as late (a tick or two at full speed: a timely trigger falls inside it). */
    public static final double LATE_SLACK = 1.0;

    /**
     * 1.2.5 J1: a face is late when a moving horse first sees it nearer than the run-up its speed needs for a full charge plus
     * the take-off point for its rise. Replay eases off rather than charge at it. A gap hop and a horse standing at the face are
     * never late.
     */
    public static boolean lateFace(double front, double run, double target, boolean hop, double speed) {
        return !hop && speed >= 0.05 && front < run + target - LATE_SLACK;
    }

    // ---- a column's footing ----
    public static final int OK = 0, OK_WATER = 1, BLOCKED = 2, HURTS = 3, UNKNOWN = 4, DROP = 5, TOO_HIGH = 6;

    /** A column state in words, for the stuck-spot log. */
    public static String stateName(int s) {
        return switch (s) {
            case OK -> "footing"; case OK_WATER -> "water"; case BLOCKED -> "in the way or no room overhead"; case HURTS -> "something that hurts";
            case UNKNOWN -> "not loaded"; case DROP -> "no floor within 8 below"; case TOO_HIGH -> "a wall past this horse's jump"; default -> "state " + s;
        };
    }

    /** state, floor, the block responsible (its y, for the client to name it), leaves in the way. */
    public static final class Col {
        public int state, blockY, leafy;
        /** 1.2.5 C: the change count when this column was read (Footing.columnChanged). */
        public long seq;
        public double floor;
        /** The lowest part of a tree in this column, above its floor: what a jump could come down on. */
        public double treeY = NO_TREE;
        public boolean crop, path;
        public double wetTop = Double.NaN;
        public boolean room, roomWater;
        /** 1.3.5: BLOCKED by a narrow solid (THIN, or a NARROW tree part) alone. */
        public boolean thin;
        /** 1.3.5: a tree part read in this column that isn't NARROW. */
        public boolean treeWide;
        /** 1.3.5: for a floor read under an overhang, the column as 1.3.3 read it (its top surface). */
        public Col upper;
        /** 1.3.4: the first hard block over the floor (its y), or NO_TREE when none was read; the block the scan stopped on; a floor chosen under an overhang. */
        public double ceil = NO_TREE;
        public int foot;
        public boolean under;
    }

    public static final double NO_TREE = 1e9;

    /** The rider's height over the horse's back (ClientProbe adds it to the horse's own height for body). */
    public static final double RIDER = 1.1;
    public static boolean testOldTrunkRoom;
    static boolean roomOnly(Horse h, double floor, double woodY) { return testOldTrunkRoom || woodY >= floor + h.body - RIDER - 0.01; }

    /**
     * The columns a stuck horse marks as in the way: two rows (hw + 0.5 and hw + 1.5 ahead) of three (left edge, middle, right
     * edge), never the column its centre stands in. Each is {x, z, under}: under = 1 when the horse's own box overlaps it.
     * 1.2.4: the caller leaves those open.
     */
    public static boolean testOldMarkUnder;
    public static boolean testOldMarkLift;

    public static List<int[]> stuckMarks(double x, double z, double fx, double fz, double hw) {
        List<int[]> out = new ArrayList<>();
        int hx = (int) Math.floor(x), hz = (int) Math.floor(z);
        int ux0 = (int) Math.floor(x - hw), ux1 = (int) Math.floor(x + hw), uz0 = (int) Math.floor(z - hw), uz1 = (int) Math.floor(z + hw);
        for (double ahead = hw + 0.5; ahead <= hw + 1.5; ahead += 1) for (double side = -hw; side <= hw + 0.01; side += hw) {
            int bx = (int) Math.floor(x + fx * ahead - fz * side), bz = (int) Math.floor(z + fz * ahead + fx * side);
            if (bx == hx && bz == hz) continue;
            out.add(new int[] {bx, bz, bx >= ux0 && bx <= ux1 && bz >= uz0 && bz <= uz1 ? 1 : 0});
        }
        return out;
    }

    /**
     * 1.3.4: the overhang reading. The column was read from a little over this horse's jump down, and the first solid was its
     * floor. So anything overhead inside that window was read as the ground: a bridge deck 4-7 over a road read as a step to
     * jump onto, and thick rock (a tunnel, an arch, a cave mouth) under the window's top read as a wall: a Belgian refused any
     * tunnel lower than 9, a 0.7 horse any lower than 5 (offline, the 1.3.3 jar). Now every standable surface in the window is
     * read, each with its ceiling (the first hard block over it), and the floor is the one nearest the line's height that has
     * room for horse and rider (a tie: the lower). With none that fits, the column reads as before (the first solid from the
     * top).
     */
    public static boolean testOldOverhang;
    /** 1.3.4: how many column reads chose a floor under an overhang (a surface below the first solid from the top). Any thread; never reset. */
    public static final java.util.concurrent.atomic.AtomicLong OVERHANG_PICKS = new java.util.concurrent.atomic.AtomicLong();

    /** What a horse would stand on in this column, looking from a little over this horse's jump above the route's height down to 8 below it. */
    public static Col column(Probe p, Horse h, int x, int z, double ry) {
        // From a little above what this horse can jump: anything that goes on up past that is a wall to go round.
        int y0 = (int) Math.floor(ry) + Math.max(3, (int) Math.ceil(h.clear) + 1), y1 = (int) Math.floor(ry) - 8;
        Col c0 = scan(p, h, x, z, ry, y0, y1, true);
        if (testOldOverhang || c0.state == UNKNOWN || c0.state == DROP) return c0;
        // The surfaces under the first one: past each hard run, down to the next open cell, then read on down from there as a column of its own,
        // its ceiling the bottom of that run.
        Col best = fits(h, c0) ? c0 : null;
        int y = c0.foot - 1;
        while (y >= y1) {
            int b;
            while (y >= y1 && !open(b = p.at(x, y, z), y, ry)) { if (kind(b) == UNLOADED) return best != null ? best : c0; y--; }
            if (y < y1) break;
            Col c = scan(p, h, x, z, ry, y, y1, false);
            if (c.state == UNKNOWN || c.state == DROP) break;
            c.ceil = y + 1;
            if (c.state == OK_WATER && c.ceil < c.floor + h.body - 0.01) { c.state = BLOCKED; c.blockY = (int) c.ceil; c.room = c.roomWater = roomOnly(h, c.floor, c.ceil); }
            if (fits(h, c) && (best == null || Math.abs(level(c) - ry) < Math.abs(level(best) - ry) - 1e-6
                    || Math.abs(Math.abs(level(c) - ry) - Math.abs(level(best) - ry)) <= 1e-6)) best = c;   // a tie goes to the lower (read later)
            y = c.foot - 1;
        }
        if (best == null || best == c0) return c0;
        OVERHANG_PICKS.incrementAndGet();
        best.under = true;
        best.upper = c0;
        return best;
    }

    private static boolean fits(Horse h, Col c) {
        return (c.state == OK || c.state == OK_WATER || c.state == HURTS) && c.ceil >= level(c) + h.body - 0.01;
    }

    private static double level(Col c) { return c.state == HURTS ? c.foot + 1 : c.floor; }

    /** A cell the scan looks past (air, a crop, leaves, wood that isn't the line's own log): the space over a surface. */
    private static boolean open(int b, int y, double ry) {
        int k = kind(b);
        return k == AIR || k == CROP || k == LEAVES || !testOldTrees && (k == TREE || k == LOG && Math.abs(y + top(b) - ry) > 0.6);
    }

    /** The 1.3.3 column read, from yTop down to y1. wallTop: a solid at yTop is a wall too high to matter (the first read only). */
    private static Col scan(Probe p, Horse h, int x, int z, double ry, int y0, int y1, boolean wallTop) {
        Col c = new Col();
        for (int y = y0; y >= y1; y--) {
            int b = p.at(x, y, z), k = kind(b);
            if (k == UNLOADED) { c.state = UNKNOWN; c.blockY = y; c.foot = y; return c; }
            if (k == AIR) continue;
            if (k == CROP) { c.crop = true; continue; }
            if (k == LEAVES) { c.leafy++; continue; }
            // Wood is never footing. A log the recording rode across, at the line's own height, is a floor. Anything else is looked past:
            // the horse fits under it or it's in the way, by the room check below.
            if (!testOldTrees && (k == TREE || k == LOG && Math.abs(y + top(b) - ry) > 0.6)) { c.treeY = y; if ((b & NARROW) == 0) c.treeWide = true; continue; }
            c.foot = y;
            if (k == HARM) { c.state = HURTS; c.blockY = y; return c; }
            if (k == BARRIER || k == THIN) { c.state = BLOCKED; c.blockY = y; c.thin = k == THIN; return c; }
            if (k == WATER) { c.state = OK_WATER; c.floor = y + top(b); c.blockY = y; if (c.treeY < c.floor + h.body - 0.01) { c.state = BLOCKED; c.blockY = (int) c.treeY; c.room = c.roomWater = roomOnly(h, c.floor, c.treeY); c.thin = !c.treeWide; } return c; }
            // SOLID: a wall that goes on up past where we started looking is too high to matter.
            if (wallTop && y == y0) { c.state = TOO_HIGH; c.blockY = y; c.floor = y + top(b); return c; }
            c.floor = y + top(b);
            c.blockY = y;
            if (wet(b)) c.wetTop = y + 0.89;
            if (k == FARM) c.crop = true;
            if (k == PATH) c.path = true;
            if (c.treeY < c.floor + h.body - 0.01) { c.state = BLOCKED; c.blockY = (int) c.treeY; c.room = roomOnly(h, c.floor, c.treeY); c.thin = !c.treeWide; return c; }
            // Room above for the horse and its rider. Up to y0 the scan down has read it already (air or leaves); above that it's unread.
            for (int yy = y0 + 1; yy <= (int) Math.floor(c.floor + h.body - 0.01); yy++) {
                int a = p.at(x, yy, z), ka = kind(a);
                if (ka == UNLOADED) break;
                if (ka == LEAVES) { c.leafy++; continue; }
                if (ka == SOLID || ka == BARRIER || ka == THIN || ka == TREE || ka == LOG || ka == FARM || ka == PATH) { c.state = BLOCKED; c.blockY = yy; c.room = ka != BARRIER && ka != THIN && roomOnly(h, c.floor, yy); c.thin = narrowPart(a); return c; }
            }
            c.state = OK;
            return c;
        }
        c.state = DROP;
        c.blockY = y1;
        c.foot = y1;
        return c;
    }

    // ---- the plan ----
    public static final int GO = 0, NO_WAY = 1, NO_LAND = 2, MOB = 3;
    public static final int E_WALK = 0, E_JUMP = 1, E_HOP = 2;

    public static final class Point {
        public double x, z, floor;
        public boolean water;
        public int edge;          // how the horse got here from the point before: walk, jump, hop
        public double rise;       // for a jump or hop: the rise
        public double along;      // path length from the start
        public double arc, off;   // on the route
        public double margin;
        public boolean path;
    }

    public static final class Plan {
        public int status;
        public final List<Point> pts = new ArrayList<>();
        public double reachedArc;                 // how far along the route it got, when it failed
        public int whatState; public int[] whatAt; // what stopped it: a column state and the block, for the client to name
        public int mobHit = -1;                   // which mob circle stopped it, if one did
        public int expanded;
        public double limit = -1;
        public String whyShort;                   // 1.3.0: why it went no further out than it did (a straying ride's plans only; Footing.whyShort)
        public String rule = "";
        /** 1.3.0: the search's jump refusals, kept even when the plan goes (the way round may be a swim). */
        public final java.util.Map<String, Integer> jumpsRefused = new java.util.TreeMap<>();
        public double ruleRise = Double.NaN;
        public double sink = Double.NaN;
        public boolean escaped;
        /** 1.3.5: planned out past a narrow solid in the footprint where the horse stands. */
        public boolean thinEscaped;
        public boolean toSpot;
        /** 1.3.5: planned out from under cover lower than horse and rider, the rider ducked. */
        public boolean coverEscaped;
        /** 1.4.3: this plan walked out of something that hurts where the horse stood (HARM_ESCAPE). */
        public boolean harmEscaped;
        public int nearWater, nearCliff, onCrops, onPath, nearBank;
        /** Which side of the line this plan leaves it on, +1 or -1, or 0 if it stays within 0.75: hand it back as Ask.side next plan. */
        public int side;
        public double length() { return pts.isEmpty() ? 0 : pts.get(pts.size() - 1).along; }

        /** Nearest point on the path to (x, z): {along, signed side}. Side is positive to the right of the path's way. */
        public double[] where(double x, double z) {
            double best = Double.MAX_VALUE, at = 0, side = 0;
            for (int i = 1; i < pts.size(); i++) {
                Point a = pts.get(i - 1), b = pts.get(i);
                double vx = b.x - a.x, vz = b.z - a.z, l2 = vx * vx + vz * vz;
                double t = l2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((x - a.x) * vx + (z - a.z) * vz) / l2));
                double qx = a.x + vx * t, qz = a.z + vz * t, d = Math.hypot(x - qx, z - qz);
                if (d < best) { best = d; at = a.along + (b.along - a.along) * t; side = Math.signum(vx * (z - a.z) - vz * (x - a.x)) * d; }
            }
            return new double[] {at, side};   // cross > 0 is the right of the way (x east, z south)
        }

        public double[] at(double along) {
            if (pts.isEmpty()) return new double[] {0, 0, 0};
            if (along <= 0) { Point p = pts.get(0); return new double[] {p.x, p.floor, p.z}; }
            for (int i = 1; i < pts.size(); i++) {
                Point a = pts.get(i - 1), b = pts.get(i);
                if (b.along >= along) {
                    double t = b.along - a.along < 1e-9 ? 0 : (along - a.along) / (b.along - a.along);
                    return new double[] {a.x + (b.x - a.x) * t, a.floor + (b.floor - a.floor) * t, a.z + (b.z - a.z) * t};
                }
            }
            Point p = pts.get(pts.size() - 1);
            return new double[] {p.x, p.floor, p.z};
        }

        /** The first jump or hop on the path after this far along: its index, or -1. */
        public int nextJump(double from) {
            for (int i = 1; i < pts.size(); i++) if (pts.get(i).edge != E_WALK && pts.get(i).along > from - 0.25) return i;
            return -1;
        }

        /** The sharpest turn over 3-block chords from along a to along b, in degrees. */
        public double bend(double a, double b) {
            double worst = 0;
            for (double s = a; s + 6 <= Math.min(b, length()) + 0.01; s += 1) {
                double[] p = at(s), q = at(s + 3), r = at(s + 6);
                double h1 = Math.atan2(q[2] - p[2], q[0] - p[0]), h2 = Math.atan2(r[2] - q[2], r[0] - q[0]);
                double d = Math.toDegrees(h2 - h1);
                while (d > 180) d -= 360;
                while (d < -180) d += 360;
                worst = Math.max(worst, Math.abs(d));
            }
            return worst;
        }
    }

    /** Settings for one plan. */
    public static final class Ask {
        public double half;              // corridor half-width: Trail 3, Wide 8
        public double ahead = 20;        // route blocks ahead to plan
        public double pull = 0.8;        // cost per block per block off the line: Trail holds it, Wide lets it straighten
        public double leaf = 0.15;       // cost per block per leaf overhead, up to 4
        public double swim = 0.5;        // extra cost per block of water
        public double straightTol = 0.5; // how much further off the line than its ends a straightened stretch may go
        public double back = 1e9;        // how far behind the horse along the line the search may go: dear water would otherwise send it flooding back over all the land behind
        public double sideCost = SIDE_COST;
        public boolean bothSides;        // planBest costs the other way round too
        public boolean wetEdge;          // any water under the footprint counts as water: a horse half over a pool's edge slips in
        public boolean holdOut;          // the corridor is a real edge: plans keep a little inside it, and a horse already past it may not be planned further out
        /** 1.3.0 2D straying: how far past half a learning route's plan may go, paying STRAY_COST a block for each block out (0 = none). */
        public double stray;
        public double arcStep = 6;       // how far along the line one grid step may claim to have got: a weak pull lets a search hop across a hairpin to the far leg and call that the goal
        double minArc;
        public int maxNodes = 9000;
        public double[][] mobs = new double[0][];   // {x, z, radius}
        /**
         * The side the last plan went round on (Plan.side). Something dead on the line costs the same both ways, so rounding
         * decides the side afresh each plan: 4 to 7 switches on the way to a husk, the last 3.7 from it, so the horse reached it
         * still on the line and turned hard and late. Going the other way now costs a little more. It breaks a tie and never
         * forbids a side.
         */
        public int side;
        /** Rig only (offline RideRun): +1 or -1 shuts the other side of the line, past 0.75 off it, so both ways round can be costed. */
        public int onlySide;
    }

    static final double SIDE_COST = 0.5;

    public static double ONE_HALF = 16;
    /** 1.3.0 2F: a plan's shape as one number (points to a quarter block, edges, water), so a server plan and a client plan can be compared. */
    public static int planHash(Plan p) {
        if (p == null || p.status != GO) return 0;
        int hsh = 17;
        for (Point q : p.pts) hsh = 31 * (31 * (31 * (31 * (31 * hsh + (int) Math.round(q.x * 4)) + (int) Math.round(q.z * 4)) + (int) Math.round(q.floor * 4)) + q.edge) + (q.water ? 1 : 0);
        return hsh;
    }
    /** 1.3.0 2D straying: a learning route's plan may go STRAY past its width, at STRAY_COST a block per block out. */
    public static final double STRAY = 2, STRAY_COST = 0.25;
    public static boolean testOldStray;
    public static boolean testOldStrayLimit;
    public static boolean testOldWidth;
    public static boolean testOldWaterJump;
    /** Offline harness only: the last search's node and cost maps (RideRun planat), null in game. */
    public static final class Debug { public Map<Long, double[]> nodes, best; }
    public static Debug debugSearch;

    /**
     * A route's plan settings. Trail holds its line. Wide picks the better way inside its 8 blocks: leaves cost nothing (Icy's
     * leaf_passthrough lets a horse through them, and their cost sent it the long way round trees), the line pulls only weakly,
     * and water costs more than any land way in the corridor could, so it swims only when no land way is in view.
     */
    public static Ask routeAsk(boolean wide) {
        // 1.3.0 2C one width: every route plans as Wide did, ONE_HALF either side.
        if (!testOldWidth) wide = true;
        Ask a = new Ask();
        a.half = testOldWidth ? (wide ? 8 : 3) : ONE_HALF;
        a.ahead = wide ? 24 : 20;
        a.pull = wide ? 0.08 : 0.8;
        a.maxNodes = wide ? 6000 : 3000;
        // Land over water: Trail's narrow corridor swam for little; now a land way inside it is worth several blocks.
        if (!wide && !testOldRails) a.swim = TRAIL_SWIM;
        if (wide && !testOldWide) { a.pull = WIDE_PULL; a.leaf = 0; a.swim = WIDE_SWIM; a.straightTol = 99; a.back = 6; a.sideCost = WIDE_SIDE; a.arcStep = 1.5; a.wetEdge = true; a.bothSides = true; a.holdOut = !testOldLimit; }
        return a;
    }

    /**
     * Crops cost as a long detour (avoided, never forbidden). A path or road has no margins, and a worn path wins if up to 1.3
     * times longer.
     */
    /** SWIM_SINK is now only a reading (the plan's start depth, logged). */
    public static double EXIT_RISE = 0.9, SWIM_SINK = 0.4;   // +0.86 climbed reads +0.875 (water tops in 1/16), +1.11 refused reads +1.125
    public static boolean testOldExit;
    public static double SWIM_MARGIN = 1.0, RAIL_BANK = 3;
    public static boolean testOldSwimMargin;
    public static double CARRY_SPEED = 0.4;
    public static boolean testOldJumpCarry;
    /**
     * Out of a swim it came up under a plum branch at +2, room for the horse and not its rider; the planner refused its own
     * start cell and every cell round it for "no room overhead", so each plan reached 0 of 24 and all three step-outs failed
     * with the rider in the wall. Now, where the horse stands is refused for room overhead alone, cells within START_ESCAPE of
     * it that are refused for room alone are taken as their footing for that plan, so it can plan out from under.
     */
    public static double START_ESCAPE = 3.0;
    public static boolean testOldStartCell;
    /**
     * A detour round a walnut tree's crop ran along a bamboo stand; the horse came to stand with a stalk's block in its
     * footprint (the stalk itself is narrower than its block, so the horse fits there), its own cell read "in the way" and so
     * did every cell round it: plans reached 0 (nodes 1) and every step-out failed, in 3 of 4 rides. Now, where the horse stands
     * is refused for narrow solids alone, columns refused for a narrow solid alone within THIN_ESCAPE of it are read as if it
     * weren't there, for that plan only, so it plans out.
     */
    public static double THIN_ESCAPE = 1.5;
    /**
     * On the walk to a post only (Replay.walkOnly), narrow solids within GOAL_THIN of the walk's end are read by their middle
     * (THIN_INSET in from the block's sides, none along a row of narrow blocks) instead of their whole block. Read as absent
     * until hitch-3a: a plan ran straight through a tie rail, and the horse pushed against it for 81 ticks. Walls, fences, drops
     * and harm stay refused, so a walled-in post is still out of reach. And that walk's plan ends at the stand point itself
     * (GOAL_NEAR, else the nearest footing within GOAL_LOOSE), not anywhere level with it: hitch-3a's ended 2.8 to the side, the
     * offline run's up to 5.8, some behind the rail.
     */
    public static double GOAL_THIN = 3.0, GOAL_NEAR = 0.4, GOAL_LOOSE = 1.0, THIN_INSET = 0.25;
    public static boolean testOldThinEscape;
    /**
     * The plan jumped onto the lip from open ground, the horse came in late and ran on under it, and the held release (1.3.3)
     * rightly refused the jump. Then every cell round it read the lip's top as its floor (+4) and, where the lip rose to room 4
     * beside it, a ceiling too low over the way in: nodes 1, every step-out and re-ask stuck.
     */
    public static boolean testOldCoverEscape, testOldStepCeil;
    /**
     * 1.3.6: how far round the start the ducked read reaches. NG's pocket is a pit about 7 under the line beneath a long lip,
     * its underside 3.0 over the floor (the horse on a terrain slab: 3.0 over the slab's top). 6 frees what a short walk out
     * does; the pit itself is left to the ride back out (RideTo).
     */
    public static double DUCK_ESCAPE = 6.0;
    public static boolean testOldDuckRadius;

    /**
     * 1.4.3: a horse that got into something that hurts (a sweet berry bush it brushed on a detour) stood in it, every plan from
     * there was refused at its own feet ("column something that hurts", nodes 1), all three step-outs too, and the ride ended
     * blocked, hurt three times. Where the horse stands is refused for harm alone, the columns near the start that hurt at the
     * horse's own height are read as footing at its feet for that plan only: it walks out of the bush, and everywhere further
     * out harm is refused as before.
     */
    public static double HARM_ESCAPE = 2.5;
    public static boolean testOldHarmEscape;

    public static final double WATER_MARGIN = 2, CLIFF_MARGIN = 3, RAIL_WATER = 3, RAIL_CLIFF = 3, CROP_COST = 12, PATH_FACTOR = 1 / 1.3, TRAIL_SWIM = 3;

    static final double WIDE_PULL = 0.02, WIDE_SWIM = 100, WIDE_SIDE = 0.05, WET_EDGE = 0.02;   // a hoof at the water's edge: worth a couple of blocks' detour, never a swim instead

    /**
     * Keeps Wide's dear water from pinning a horse at a bank. No progress along the line for STALL ticks and it stops avoiding
     * water, until it has swum and come out.
     */
    public static final class Banks {
        private static final int STALL = 40;
        /**
         * 1.3.8 BK: the give-up armed on any land stall and held until the horse had swum, so 500 blocks on the river the rough
         * plan went round cost 0.5 a block and the ride swam it.
         */
        public static boolean testOldBanks;
        public static final double EXPIRE = 16;
        private double best = -1, armArc;
        private int bestAt;
        private boolean giveUp, swum;
        public int stalls, expiries, dryStalls;
        /** What changed on the last tick: null, or a few words for the log. */
        public String said;

        public void tick(int ticks, double arc, boolean inWater) { tick(ticks, arc, inWater, () -> true); }

        public void tick(int ticks, double arc, boolean inWater, java.util.function.BooleanSupplier waterAhead) {
            said = null;
            boolean old = testOldBanks;
            if (arc > best + 0.5 || best < 0) { best = arc; bestAt = ticks; }
            if (!giveUp && !inWater && ticks - bestAt > STALL) {
                if (old || waterAhead.getAsBoolean()) { giveUp = true; swum = false; stalls++; armArc = arc; said = "armed: no progress for " + STALL + " ticks at a bank, water costs " + SWIM_ANYWAY + " a block until it has swum"; }
                else { dryStalls++; bestAt = ticks; }
            }
            if (giveUp && inWater) swum = true;
            if (giveUp && swum && !inWater) { giveUp = false; bestAt = ticks; best = arc; if (!old) said = "cleared: swum and out"; }
            if (giveUp && !swum && !old && arc > armArc + EXPIRE) { giveUp = false; expiries++; bestAt = ticks; best = arc; said = "expired: " + Math.round(EXPIRE) + " blocks on without a swim"; }
        }

        public void apply(Ask a) { if (giveUp) a.swim = SWIM_ANYWAY; }
        private static final double SWIM_ANYWAY = 0.5;
    }

    /** +1 or -1: which side of the line a point is, by the same cross as Plan.where; 0 within 0.25 of it. */
    /**
     * 1.3.0: why a plan went no further out. At the plan's furthest point, steps outward half a block at a time up to its limit
     * and reads each spot as the search would: its state, and the per-block cost terms there against the furthest point's (the
     * water's edge, the guard rails' margin, straying, the pull to the line, swimming). The first step out names what won: a
     * state that refuses it, or the term that grew the most. Null when the plan reached its limit.
     */
    public static String whyShort(Maker m, Route r, Horse h, Ask ask, Plan p) {
        if (p == null || p.status != GO || p.limit < 0 || p.pts.isEmpty()) return null;
        Point far = null;
        for (Point q : p.pts) if (far == null || Math.abs(q.off) > Math.abs(far.off)) far = q;
        double off0 = Math.abs(far.off);
        if (off0 >= p.limit - 0.5) return null;
        int side = sideOf(r, far.arc, far.x, far.z);
        if (side == 0) side = 1;
        double[] a = r.at(far.arc), b = r.at(Math.min(r.length, far.arc + 0.5));
        double vx = b[0] - a[0], vz = b[2] - a[2], l = Math.max(1e-6, Math.hypot(vx, vz)), nx = -vz / l * side, nz = vx / l * side;
        double[] base = terms(m, r, h, ask, a[0] + nx * off0, a[2] + nz * off0, far.arc, off0);
        StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT, "out to %.1f of %.1f allowed at %.0f along; there %s", off0, p.limit, far.arc, describe(base)));
        String won = null;
        for (double off = Math.floor(off0 * 2) / 2 + 0.5; off <= p.limit + 1e-6; off += 0.5) {
            double[] t = terms(m, r, h, ask, a[0] + nx * off, a[2] + nz * off, far.arc, off);
            sb.append(String.format(java.util.Locale.ROOT, "; %.1f: %s", off, describe(t)));
            if (won != null) continue;
            if (t[0] != OK && t[0] != OK_WATER) { won = "the footing (" + stateName((int) t[0]) + ")"; continue; }
            String[] names = {"the water's edge", "swimming", "the guard rails' margin", "the pull to the line", "straying's cost"};
            double bestRise = 0.005; int bi = -1;
            for (int i = 0; i < 5; i++) { double rise = t[2 + i] - base[2 + i]; if (rise > bestRise) { bestRise = rise; bi = i; } }
            int big = 0; for (int i = 1; i < 5; i++) if (t[2 + i] > t[2 + big]) big = i;
            won = (bi < 0 ? "no cost grew (a plan's goal or the smoothing kept it in)" : names[bi] + String.format(java.util.Locale.ROOT, " (+%.2f a block)", bestRise))
                    + String.format(java.util.Locale.ROOT, "; the biggest term there: %s %.2f a block, of %.2f", names[big], t[2 + big], t[1]);
        }
        return sb.append("; stopped by ").append(won == null ? "nothing read" : won).toString();
    }

    /** {state, total per block, water's edge, swimming, margin, pull, stray} at a spot, as the search costs a block of it. */
    private static double[] terms(Maker m, Route r, Horse h, Ask ask, double x, double z, double arc, double off) {
        double[] f = m.node(h, r, x, z, arc);
        boolean wet = f[2] > 0, edge = f.length > 8 && f[8] > 0;
        double margin = f.length > 9 ? f[9] : 0;
        double eTerm = !wet && ask.wetEdge && edge ? WET_EDGE * ask.swim : 0, sTerm = wet ? ask.swim : 0;
        double pull = ask.pull * off, stray = off > ask.half ? STRAY_COST * (off - ask.half) : 0;
        return new double[] {f[0], 1 + eTerm + sTerm + margin + pull + stray, eTerm, sTerm, margin, pull, stray};
    }

    private static String describe(double[] t) {
        if (t[0] != OK && t[0] != OK_WATER) return stateName((int) t[0]);
        return String.format(java.util.Locale.ROOT, "%.2f a block (edge %.2f, swim %.2f, margin %.2f, pull %.2f, stray %.2f)", t[1], t[2], t[3], t[4], t[5], t[6]);
    }

    private static int sideOf(Route r, double arc, double x, double z) {
        double[] a = r.at(arc), b = r.at(arc + 0.5);
        double vx = b[0] - a[0], vz = b[2] - a[2], l = Math.hypot(vx, vz);
        if (l < 1e-6) return 0;
        double c = (vx * (z - a[2]) - vz * (x - a[0])) / l;
        return Math.abs(c) < 0.25 ? 0 : (int) Math.signum(c);
    }

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    /** Columns, cached per plan-maker: blocks don't change often, and a re-plan mostly re-reads the same ground. */
    public static final class Maker {
        Probe probe;
        final Map<Long, Col> cols = new HashMap<>();
        final Map<Long, double[]> rails = new HashMap<>();
        /** They stay for the ride, through forget(). */
        final java.util.Set<Long> nogo = new java.util.HashSet<>();
        /** Read like a stuck mark. */
        public Edit.Areas areas = Edit.Areas.NONE;
        public int columnReads;
        double escapeX, escapeZ, escapeR;
        public void escape(double x, double z, double r) { escapeX = x; escapeZ = z; escapeR = r; }
        /** Refused here, and only for room overhead: the same cell taken out from under is footing. */
        /** 1.3.5: the columns near a start under cover, read at the horse's own height (duckY) with the rider ducked. */
        double duckX, duckZ, duckR, duckY;
        /** 1.4.3: the columns near a start that hurt at the horse's own feet (harmY), read as footing there (HARM_ESCAPE). */
        double harmX, harmZ, harmR, harmY;
        public void escapeHarm(double x, double z, double r, double y) { harmX = x; harmZ = z; harmR = r; harmY = y; }
        /** Where the horse stands refused for harm at its feet alone: with harm at the feet read as footing, it is OK. */
        boolean inHarmOnly(Horse h, Route r, double cx, double cz, double hy, double arcHint) {
            if (node(h, r, cx, cz, arcHint)[0] != HURTS) return false;
            double hx0 = harmX, hz0 = harmZ, hr = harmR, hyy = harmY;
            escapeHarm(cx, cz, 0.01, hy);
            try { return node(h, r, cx, cz, arcHint)[0] == OK; } finally { escapeHarm(hx0, hz0, hr, hyy); }
        }
        /** A hurting column at the feet: the harm block at them (a plant they stand in) or just under them (a hot floor they stand on). */
        boolean harmAtFeet(Col c) { return c.state == HURTS && (c.foot == (int) Math.floor(harmY + 0.05) || c.foot + 1 == (int) Math.floor(harmY + 0.05)); }
        private final Map<Long, Col> duckCols = new HashMap<>();
        public void escapeDuck(double x, double z, double r, double y) { duckX = x; duckZ = z; duckR = r; if (duckY != y) duckCols.clear(); duckY = y; }
        Col colDuck(Horse h, int x, int z) {
            long k = ((long) x << 32) ^ (z & 0xffffffffL);
            if (nogo.contains(k)) { Col n = new Col(); n.state = BLOCKED; n.blockY = (int) Math.floor(duckY); return n; }
            Col c = duckCols.get(k);
            if (c != null) return c;
            c = column(probe, h.ducked(), x, z, duckY);
            if (c.state != UNKNOWN) duckCols.put(k, c);
            return c;
        }
        /**
         * The horse on the ground under cover: a hard block over its footprint lower than horse and rider, none lower than the horse itself,
         * and its cell read at its own height with the rider ducked is footing.
         */
        boolean underCover(Horse h, Route r, double hx, double hy, double hz, double cx, double cz, double arcHint) {
            int x0 = (int) Math.floor(hx - h.half + 0.02), x1 = (int) Math.floor(hx + h.half - 0.02), z0 = (int) Math.floor(hz - h.half + 0.02), z1 = (int) Math.floor(hz + h.half - 0.02);
            boolean low = false;
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++)
                for (int y = (int) Math.floor(hy + 0.05); y <= (int) Math.floor(hy + h.body - 0.01); y++) {
                    int k = kind(probe.at(x, y, z));
                    if (k != SOLID && k != BARRIER && k != THIN && k != FARM && k != PATH) continue;
                    if (y < hy + h.body - RIDER - 0.01) return false;   // in the horse itself: not cover, a wall
                    low = true;
                }
            if (!low) return false;
            double dx = duckX, dz = duckZ, dr = duckR, dy = duckY;
            escapeDuck(cx, cz, 0.01, hy);
            try { double[] n = node(h, r, cx, cz, arcHint); return n[0] == OK && Math.abs(n[1] - hy) < 0.6; } finally { escapeDuck(dx, dz, dr, dy); }
        }
        /** 1.3.5: narrow solids near the start, read as absent while a plan is made from a start refused for them alone. */
        double thinX, thinZ, thinR;
        double goalX, goalZ, goalR;
        public void goalThin(double x, double z, double r) { goalX = x; goalZ = z; goalR = r; }
        private final Map<Long, Col> thinCols = new HashMap<>();
        boolean clearsMiddle(Horse h, double cx, double cz, int x, int y, int z) {
            double ix = narrowPart(probe.at(x - 1, y, z)) || narrowPart(probe.at(x + 1, y, z)) ? 0 : THIN_INSET, iz = narrowPart(probe.at(x, y, z - 1)) || narrowPart(probe.at(x, y, z + 1)) ? 0 : THIN_INSET;
            double x0 = x + ix, x1 = x + 1 - ix, z0 = z + iz, z1 = z + 1 - iz;
            return cx + h.half <= x0 || cx - h.half >= x1 || cz + h.half <= z0 || cz - h.half >= z1;
        }
        public void escapeThin(double x, double z, double r) { thinX = x; thinZ = z; thinR = r; }
        /** Refused here, and only for narrow solids: the same cell with them read as absent is footing. */
        boolean underThinOnly(Horse h, Route r, double cx, double cz, double arcHint) {
            if (node(h, r, cx, cz, arcHint)[0] != BLOCKED) return false;
            double tx = thinX, tz = thinZ, tr = thinR;
            escapeThin(cx, cz, h.half + 1);
            try { return node(h, r, cx, cz, arcHint)[0] == OK; } finally { escapeThin(tx, tz, tr); }
        }
        /** The column with narrow solids read as air (only ever asked while escaping them). */
        Col colNoThin(Horse h, Route r, int x, int z, double arcHint) {
            long k = ((long) x << 32) ^ (z & 0xffffffffL);
            Col c = thinCols.get(k);
            if (c != null) return c;
            final Probe base = probe;
            Probe p = (px, py, pz) -> { int b = base.at(px, py, pz); return narrowPart(b) ? code(AIR, 0) : b; };
            double[] o = new double[2];
            r.project(x + 0.5, r.at(arcHint)[1], z + 0.5, Math.max(0, arcHint - 30), Math.min(r.length, arcHint + 30), o);
            c = column(p, h, x, z, r.at(o[0])[1]);
            if (c.state != UNKNOWN) thinCols.put(k, c);
            return c;
        }
        boolean underRoomOnly(Horse h, Route r, double cx, double cz, double arcHint) {
            if (node(h, r, cx, cz, arcHint)[0] != BLOCKED) return false;
            double ex = escapeX, ez = escapeZ, er = escapeR;
            escape(cx, cz, 0.01);
            try { return node(h, r, cx, cz, arcHint)[0] == OK; } finally { escape(ex, ez, er); }
        }
        public Maker(Probe p) { probe = p; }
        public void forget() { cols.clear(); rails.clear(); thinCols.clear(); duckCols.clear(); }
        /** 1.3.0: a maker over another probe (the planner thread's block copy) with this one's stuck marks and start-cell escape. */
        /** 1.3.0: the planner thread's maker, kept across rounds: the round's copy, and the main thread's stuck marks and escape as they stand. */
        public void use(Probe p, java.util.Set<Long> marks, double ex, double ez, double er) {
            probe = p;
            for (Long k : marks) if (nogo.add(k)) { cols.remove(k); rails.clear(); }
            if (nogo.retainAll(marks)) rails.clear();
            escapeX = ex; escapeZ = ez; escapeR = er;
        }
        public static Maker forkMarks(Probe p, java.util.Set<Long> marks, double ex, double ez, double er) {
            Maker k = new Maker(p); k.nogo.addAll(marks); k.escapeX = ex; k.escapeZ = ez; k.escapeR = er; return k;   // areas: the caller sets them
        }
        public Maker fork(Probe p) { Maker k = new Maker(p); k.nogo.addAll(nogo); k.areas = areas; k.escapeX = escapeX; k.escapeZ = escapeZ; k.escapeR = escapeR; k.goalX = goalX; k.goalZ = goalZ; k.goalR = goalR; return k; }
        /** 1.3.6: lift the stuck marks under this horse's footprint where it stands; how many were lifted. */
        public int unmarkUnder(Horse h, double hx, double hz) {
            if (testOldMarkLift || testOldMarkUnder || nogo.isEmpty()) return 0;
            int n = 0;
            for (int x = (int) Math.floor(hx - h.half + 0.02); x <= (int) Math.floor(hx + h.half - 0.02); x++)
                for (int z = (int) Math.floor(hz - h.half + 0.02); z <= (int) Math.floor(hz + h.half - 0.02); z++) {
                    long k = ((long) x << 32) ^ (z & 0xffffffffL);
                    if (nogo.remove(k)) { cols.remove(k); n++; }
                }
            if (n > 0) rails.clear();
            return n;
        }
        /** 1.3.6: this column is a stuck mark (for the log: a mark reads as in the way at the line's height, where there may be only air). */
        public boolean marked(int x, int z) { return nogo.contains(((long) x << 32) ^ (z & 0xffffffffL)); }
        public void nogo(int x, int z) { nogo.add(((long) x << 32) ^ (z & 0xffffffffL)); cols.remove(((long) x << 32) ^ (z & 0xffffffffL)); rails.clear(); }
        public int nogoCount() { return nogo.size(); }

        Col col(Horse h, Route r, int x, int z, double arcHint) {
            long k = ((long) x << 32) ^ (z & 0xffffffffL);
            if (nogo.contains(k) || areas.holds(x, z)) { Col n = new Col(); n.state = BLOCKED; n.blockY = (int) Math.floor(r.at(arcHint)[1]); return n; }
            Col c = cols.get(k);
            if (c != null && (testOldCache || changedAt(k) <= c.seq)) return c;   // 1.2.5 C: changed since it was read: read it again
            double[] o = new double[2];
            r.project(x + 0.5, r.at(arcHint)[1], z + 0.5, Math.max(0, arcHint - 30), Math.min(r.length, arcHint + 30), o);
            double ry = r.at(o[0])[1];
            long seqAt = probe.seq() >= 0 ? probe.seq() : seqNow();   // a copy's blocks are as of when it was taken, not of now
            c = column(probe, h, x, z, ry);
            c.seq = seqAt;
            columnReads++;
            // 1.3.0: an unloaded read isn't kept: on the planner thread "unloaded" can just mean outside this round's copy.
            if (c.state != UNKNOWN) cols.put(k, c);
            return c;
        }

        /** A node's footing: the highest floor under its footprint, or why it can't stand there. {state, floor, water, leafy, blockX, blockY, blockZ}. */
        public double[] node(Horse h, Route r, double cx, double cz, double arcHint) {
            int x0 = (int) Math.floor(cx - h.half + 0.02), x1 = (int) Math.floor(cx + h.half - 0.02);
            int z0 = (int) Math.floor(cz - h.half + 0.02), z1 = (int) Math.floor(cz + h.half - 0.02);
            double floor = -1e9, treeY = NO_TREE, waterTop = -1e9, ceil = NO_TREE; boolean any = false, water = true, wetEdge = false; int leafy = 0, bx = x0, by = 0, bz = z0;
            boolean escaping = escapeR > 0 && Math.hypot(cx - escapeX, cz - escapeZ) <= escapeR;
            boolean atGoal = goalR > 0 && Math.hypot(cx - goalX, cz - goalZ) <= goalR;
            boolean thinning = thinR > 0 && !atGoal && Math.hypot(cx - thinX, cz - thinZ) <= thinR;
            boolean ducking = duckR > 0 && Math.hypot(cx - duckX, cz - duckZ) <= duckR;
            boolean harming = harmR > 0 && Math.hypot(cx - harmX, cz - harmZ) <= harmR;
            int nxc = x1 - x0 + 1;
            Col[] cs = new Col[nxc * (z1 - z0 + 1)];
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
                Col c = ducking ? colDuck(h, x, z) : col(h, r, x, z, arcHint);   // 1.3.5: out from under cover, at the horse's height, near the start only
                if (c.state == BLOCKED && c.thin && (thinning || atGoal && clearsMiddle(h, cx, cz, x, c.blockY, z))) c = colNoThin(h, r, x, z, arcHint);   // 1.3.5: out past a narrow solid, near the start only
                cs[(z - z0) * nxc + (x - x0)] = c;
            }
            // 1.3.5: a column's floor under an overhang with no room under another column's higher floor reads its top surface instead.
            if (!testOldStepCeil && !ducking) for (int pass = 0; pass < cs.length; pass++) {
                double f = -1e9; for (Col c : cs) if (c.state == OK || c.state == OK_WATER) f = Math.max(f, c.floor);
                boolean swapped = false;
                for (int i = 0; i < cs.length; i++) if (cs[i].under && cs[i].upper != null && cs[i].ceil < f + h.body - 0.01) { cs[i] = cs[i].upper; swapped = true; }
                if (!swapped) break;
            }
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
                Col c = cs[(z - z0) * nxc + (x - x0)];
                int st = c.state == BLOCKED && c.room && escaping ? (c.roomWater ? OK_WATER : OK) : c.state;   // 1.2.3: out from under, near the start only
                boolean outOfHarm = harming && harmAtFeet(c);   // 1.4.3: out of harm at the feet, near the start only
                if (outOfHarm) st = OK;
                if (st == BLOCKED || st == HURTS || st == UNKNOWN || st == TOO_HIGH)
                    return new double[] {st, 0, 0, 0, x, c.blockY, z, c.treeY};
                treeY = Math.min(treeY, c.treeY);
                if (st != DROP) ceil = Math.min(ceil, c.ceil);
                wetEdge |= st == OK_WATER;
                if (st == OK_WATER) waterTop = Math.max(waterTop, c.floor); else if (st == OK && !Double.isNaN(c.wetTop)) waterTop = Math.max(waterTop, c.wetTop);
                leafy += c.leafy;
                if (st == DROP) { if (!any) by = c.blockY; continue; }   // 1.3.0: a drop beside the floor never renames the floor block (it named air)
                any = true;
                // The block it would stand on, for naming a bank too high to jump.
                double cf = outOfHarm ? Math.floor(harmY + 0.05) : c.floor;
                if (cf > floor) { floor = cf; water = st == OK_WATER; bx = x; by = c.blockY; bz = z; }
            }
            if (!any) return new double[] {DROP, 0, 0, 0, x0, by, z0, treeY};
            // Harm keeps a margin round the footprint: the horse steers a little off its plan, and a hoof at the edge of magma burns
            // (5a HZ: hurt by hotFloor at the edge, 1.0). Only harm: a margin for solid things would close gaps a horse fits through.
            int hx0 = (int) Math.floor(cx - h.half - HARM_MARGIN), hx1 = (int) Math.floor(cx + h.half + HARM_MARGIN);
            int hz0 = (int) Math.floor(cz - h.half - HARM_MARGIN), hz1 = (int) Math.floor(cz + h.half + HARM_MARGIN);
            for (int x = hx0; x <= hx1; x++) for (int z = hz0; z <= hz1; z++) {
                if (x >= x0 && x <= x1 && z >= z0 && z <= z1) continue;
                Col c = col(h, r, x, z, arcHint);
                if (c.state == HURTS && !(harming && harmAtFeet(c))) return new double[] {HURTS, 0, 0, 0, x, c.blockY, z, treeY};
            }
            double[] rl = water ? swimRails(h, r, cx, cz, arcHint, floor) : rails(h, r, cx, cz, arcHint, floor);
            // 1.3.5: a ducked read has room for the horse, not its rider: the search's guards add the rider back, so it walks out under, never jumps.
            if (ducking && ceil < NO_TREE) ceil += RIDER;
            return new double[] {OK, floor, water ? 1 : 0, leafy, bx, by, bz, treeY, wetEdge ? 1 : 0, rl[0], rl[1], rl[2], waterTop, ceil};
        }

        /**
         * The margin is measured from the footprint's edge to the nearest water column, and to the nearest column whose floor is
         * a drop past this horse's safe fall (or no floor in reach). Crops and paths by the column under the horse's centre, so
         * a path through a field is ridden and the field isn't.
         */
        double[] swimRails(Horse h, Route r, double cx, double cz, double arcHint, double surface) {
            if (testOldSwimMargin) return NO_RAILS;
            long k = ~((Math.round(cx * 2) << 32) ^ (Math.round(cz * 2) & 0xffffffffL));
            double[] got = rails.get(k);
            if (got != null) return got;
            double bd = 99;
            int x0 = (int) Math.floor(cx - h.half - SWIM_MARGIN), x1 = (int) Math.floor(cx + h.half + SWIM_MARGIN);
            int z0 = (int) Math.floor(cz - h.half - SWIM_MARGIN), z1 = (int) Math.floor(cz + h.half + SWIM_MARGIN);
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
                double gx = Math.max(0, Math.abs(x + 0.5 - cx) - 0.5 - h.half), gz = Math.max(0, Math.abs(z + 0.5 - cz) - 0.5 - h.half), gap = Math.hypot(gx, gz);
                if (gap >= SWIM_MARGIN) continue;
                Col c = col(h, r, x, z, arcHint);
                boolean bank = c.state == TOO_HIGH || c.state == BLOCKED || c.state == OK && c.floor - surface > EXIT_RISE;
                if (bank) bd = Math.min(bd, gap);
            }
            got = bd < SWIM_MARGIN ? new double[] {(SWIM_MARGIN - bd) * RAIL_BANK, 0, 8} : NO_RAILS;
            rails.put(k, got);
            return got;
        }

        double[] rails(Horse h, Route r, double cx, double cz, double arcHint, double floor) {
            if (testOldRails) return NO_RAILS;
            long k = (Math.round(cx * 2) << 32) ^ (Math.round(cz * 2) & 0xffffffffL);
            double[] got = rails.get(k);
            if (got != null) return got;
            Col mid = col(h, r, (int) Math.floor(cx), (int) Math.floor(cz), arcHint);
            boolean onPath = mid.path, onCrop = mid.crop && !mid.path;
            double wd = 99, cd = 99, reach = h.half + 0.5;
            int x0 = (int) Math.floor(cx - reach - CLIFF_MARGIN), x1 = (int) Math.floor(cx + reach + CLIFF_MARGIN);
            int z0 = (int) Math.floor(cz - reach - CLIFF_MARGIN), z1 = (int) Math.floor(cz + reach + CLIFF_MARGIN);
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
                double gx = Math.max(0, Math.abs(x + 0.5 - cx) - reach), gz = Math.max(0, Math.abs(z + 0.5 - cz) - reach), gap = Math.hypot(gx, gz);
                if (gap >= CLIFF_MARGIN) continue;
                Col c = col(h, r, x, z, arcHint);
                if (c.state == OK_WATER && gap < WATER_MARGIN) wd = Math.min(wd, gap);
                if (c.state == DROP || c.state == OK && floor - c.floor > h.safeDrop) cd = Math.min(cd, gap);
            }
            int flags = (wd < WATER_MARGIN ? 1 : 0) | (cd < CLIFF_MARGIN ? 2 : 0) | (onCrop ? 4 : 0);
            double cost = onPath ? 0 : (wd < WATER_MARGIN ? (WATER_MARGIN - wd) * RAIL_WATER : 0) + (cd < CLIFF_MARGIN ? (CLIFF_MARGIN - cd) * RAIL_CLIFF : 0);
            if (onCrop) cost += CROP_COST;
            got = new double[] {cost, onPath ? 1 : 0, flags};
            rails.put(k, got);
            return got;
        }
    }

    private static final double[] NO_RAILS = {0, 0, 0};

    /** How far round the horse's footprint a harmful block still counts as underfoot. */
    static final double HARM_MARGIN = 0.4;

    /**
     * Plans from the horse (x, feet y, z, in water or not) along the route from arc, inside the corridor. Every node is checked against the
     * real blocks; nothing is taken from the recording but the corridor.
     */
    public static Plan plan(Maker m, Route r, Horse h, Ask ask, double hx, double hy, double hz, boolean inWater, double arc) {
        m.unmarkUnder(h, hx, hz);   // 1.3.6: never refused by its own stuck marks where it stands
        // 1.2.3: where the horse stands refused for room overhead alone (it got there; its rider is in a branch): plan out from under it.
        double ex = Math.round(hx / 0.5) * 0.5, ez = Math.round(hz / 0.5) * 0.5;
        boolean esc = !testOldStartCell && m.underRoomOnly(h, r, ex, ez, arc);
        if (esc) m.escape(ex, ez, START_ESCAPE);
        // 1.3.5: where the horse stands refused for narrow solids alone (it got there: the stalk isn't where its body is): plan out past them.
        boolean thin = !esc && !testOldThinEscape && m.underThinOnly(h, r, ex, ez, arc);
        if (thin) m.escapeThin(ex, ez, THIN_ESCAPE);
        // 1.3.5: on the ground under cover lower than horse and rider (a lip it ran in under): plan out with the rider ducked.
        boolean duck = !esc && !thin && !inWater && !testOldCoverEscape && m.underCover(h, r, hx, hy, hz, ex, ez, arc);
        if (duck) m.escapeDuck(ex, ez, testOldDuckRadius ? START_ESCAPE : DUCK_ESCAPE, hy);
        // 1.4.3: standing in something that hurts at its feet (a berry bush brushed on a detour): plan out of it.
        boolean harm = !esc && !thin && !duck && !testOldHarmEscape && m.inHarmOnly(h, r, ex, ez, hy, arc);
        if (harm) m.escapeHarm(ex, ez, HARM_ESCAPE, hy);
        try {
            Plan p = planFrom(m, r, h, ask, hx, hy, hz, inWater, arc);
            p.escaped = esc;
            p.thinEscaped = thin;
            p.coverEscaped = duck;
            p.harmEscaped = harm;
            return p;
        } finally {
            m.escape(0, 0, 0);
            m.escapeThin(0, 0, 0);
            m.escapeDuck(0, 0, 0, m.duckY);
            m.escapeHarm(0, 0, 0, 0);
        }
    }

    private static Plan planFrom(Maker m, Route r, Horse h, Ask ask, double hx, double hy, double hz, boolean inWater, double arc) {
        Plan out = new Plan();
        double goalArc = Math.min(arc + ask.ahead, r.length - 0.3);
        final boolean toSpot = m.goalR > 0 && arc + ask.ahead >= r.length - 0.3;
        long nearGoal = Long.MIN_VALUE; double nearGoalD = GOAL_LOOSE;
        double[] o = new double[2];
        final double G = 0.5;
        int sx = (int) Math.round(hx / G), sz = (int) Math.round(hz / G);
        r.project(hx, hy, hz, Math.max(0, arc - 3), Math.min(r.length, arc + 6), o);
        double startOff = o[1];
        // Plain +1 lets every plan go a block past the horse, so near the edge the limit walks outward.
        double limit = testOldStrayLimit ? (ask.holdOut ? Math.max(ask.half - EDGE_SWAY, startOff + EDGE_GRACE) : Math.max(ask.half, startOff + 1)) + ask.stray
                : ask.holdOut ? Math.max(ask.half + ask.stray - EDGE_SWAY, startOff + EDGE_GRACE) : Math.max(ask.half + ask.stray, startOff + 1);
        out.limit = limit;
        ask.minArc = o[0] - ask.back;

        Map<Long, double[]> nodes = new HashMap<>();   // key -> {state, floor, water, leafy, bx, by, bz, arc, off, side}
        Map<Long, double[]> best = new HashMap<>();    // key -> {g, parent key (as double bits), edge, rise}
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));   // {f, key bits}
        long start = key(sx, sz);
        // Where the horse stands now: its own footing if the grid finds it (a swimming horse's feet are under the surface), else its feet.
        double[] sf = m.node(h, r, sx * G, sz * G, o[0]);
        boolean sOk = sf[0] == OK && Math.abs(sf[1] - hy) < 1.2;
        double sTop = sOk ? (sf[2] > 0 ? sf[1] : sf.length > 12 ? sf[12] : -1e9) : -1e9;
        double sink = inWater && sTop > -1e8 ? Math.max(0, Math.min(1.5, sTop - hy)) : SWIM_SINK;
        out.sink = sink;
        nodes.put(start, new double[] {OK, sOk ? sf[1] : hy, sOk ? sf[2] : inWater ? 1 : 0, 0, 0, 0, 0, o[0], startOff, 0, 0, 0, 0, 0, sTop > -1e8 ? sTop : inWater ? hy + sink : -1e9, sOk && sf.length > 13 ? sf[13] : NO_TREE});
        best.put(start, new double[] {0, Double.longBitsToDouble(Long.MIN_VALUE), E_WALK, 0});
        open.add(new double[] {toSpot ? Math.hypot(sx * G - m.goalX, sz * G - m.goalZ) : goalArc - o[0], Double.longBitsToDouble(start)});
        long goal = Long.MIN_VALUE, furthest = start;
        double furthestArc = o[0];
        double[] blockedBy = null; int blockedState = -1; int mobHit = -1; String blockedRule = "corridor edge or search cap, nothing refused"; double blockedRise = Double.NaN;
        java.util.Set<Long> closed = new java.util.HashSet<>();

        while (!open.isEmpty()) {
            long k = Double.doubleToRawLongBits(open.poll()[1]);
            if (!closed.add(k)) continue;
            if (++out.expanded > ask.maxNodes) break;
            double[] n = nodes.get(k);
            if (toSpot) {
                double d = Math.hypot((int) (k >> 32) * G - m.goalX, (int) k * G - m.goalZ);
                if (n[8] <= limit && d <= GOAL_NEAR) { goal = k; break; }
                if (n[8] <= limit && d < nearGoalD) { nearGoal = k; nearGoalD = d; }
            } else if (n[7] >= goalArc && n[8] <= limit) { goal = k; break; }
            if (n[7] > furthestArc) { furthestArc = n[7]; furthest = k; }
            int ix = (int) (k >> 32), iz = (int) k;
            double g = best.get(k)[0];
            for (int[] d : DIRS) {
                boolean crossing = false;   // 1.3.0: the first cell this way is water and the horse is on land: look for a jump across it
                for (int hop = 1; hop <= 6; hop++) {
                    int jx = ix + d[0] * hop, jz = iz + d[1] * hop;
                    long kk = key(jx, jz);
                    double[] nn = nodes.get(kk);
                    if (nn == null) {
                        double cx = jx * G, cz = jz * G;
                        r.project(cx, n[1], cz, Math.max(0, n[7] - 4), Math.min(r.length, n[7] + ask.arcStep), o);
                        double[] f = m.node(h, r, cx, cz, n[7]);
                        nn = new double[] {f[0], f[1], f[2], f[3], f[4], f[5], f[6], o[0], o[1], sideOf(r, o[0], cx, cz), f.length > 8 ? f[8] : 0, f.length > 9 ? f[9] : 0, f.length > 10 ? f[10] : 0, f.length > 11 ? f[11] : 0, f.length > 12 ? f[12] : -1e9, f.length > 13 ? f[13] : NO_TREE};
                        // The corridor: off the line by more than its half-width is outside, wherever the footing.
                        if (nn[8] > limit || nn[7] < ask.minArc || ask.onlySide != 0 && nn[8] >= 0.75 && nn[9] == -ask.onlySide) nn[0] = -1;
                        else for (int i = 0; i < ask.mobs.length; i++) {
                            double[] mb = ask.mobs[i];
                            if (Math.hypot(cx - mb[0], cz - mb[1]) < mb[2] + h.half) { nn[0] = -2 - i; break; }
                        }
                        nodes.put(kk, nn);
                    }
                    double left = toSpot ? Math.hypot(jx * G - m.goalX, jz * G - m.goalZ) : goalArc - nn[7];
                    int st = (int) nn[0];
                    double len = hop * G * (d[0] != 0 && d[1] != 0 ? Math.sqrt(2) : 1);
                    if (hop == 1) {
                        if (st != OK) {
                            if (st <= -2) { if (mobHit < 0) mobHit = -2 - st; }
                            else if (st >= 0 && (blockedBy == null || nn[7] > blockedBy[7])) { blockedBy = nn; blockedState = st; blockedRule = "column " + stateName(st); blockedRise = Double.NaN; }
                            // A real gap (no footing at all): maybe a hop clears it. Only from land, straight on. Never over something that
                            // hurts: the run-up and the landing sit at its edge (5a HZ hopped over magma on a flat lane and burned a hoof).
                            if (n[2] > 0 || st != DROP) break;
                            continue;
                        }
                        if (d[0] != 0 && d[1] != 0 && !(ok(nodes, m, h, r, ix + d[0], iz, n, limit, ask) && ok(nodes, m, h, r, ix, iz + d[1], n, limit, ask))) break;
                        double rise = nn[1] - n[1];
                        int edge = E_WALK;
                        // 1.3.4: under a ceiling (a floor read under an overhang), the way in needs room at the higher of the two floors.
                        if (!testOldOverhang && nn[15] < Math.max(n[1], nn[1]) + h.body - 0.01) {
                            out.jumpsRefused.merge("a ceiling over the way in", 1, Integer::sum);
                            if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = BLOCKED; blockedRule = "a ceiling too low over the way in"; blockedRise = rise; }
                            break;
                        }
                        // Out of water onto a full-block bank: a swimming horse can't climb it.
                        if (testOldExit ? n[2] > 0 && rise > 0.6 : swimExit(n, nn, sink) > EXIT_RISE) {
                            double er = testOldExit ? rise : swimExit(n, nn, sink);
                            if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = TOO_HIGH; blockedRule = testOldExit ? "out of water onto a bank over 0.6" : "out of water onto a bank past what a swimming horse climbs"; blockedRise = er; }
                            break;
                        }
                        if (rise > h.step + 0.01) {
                            if (rise > h.clear || n[2] > 0) { out.jumpsRefused.merge(rise > h.clear ? "past its jump" : "from water", 1, Integer::sum); if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = TOO_HIGH; blockedRule = rise > h.clear ? "a rise past this horse's jump" : "a jump from water"; blockedRise = rise; } break; }
                            if (!testOldOverhang && n[15] < nn[1] + h.body - 0.01) { out.jumpsRefused.merge("a ceiling over the take-off", 1, Integer::sum); if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = BLOCKED; blockedRule = "a ceiling too low over the take-off"; blockedRise = rise; } break; }
                            if (treeInFlight(m, h, r, n, jx, jz, d)) { out.jumpsRefused.merge("wood in flight", 1, Integer::sum); if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = BLOCKED; blockedRule = "wood in the jump's flight"; blockedRise = rise; } break; }
                            if (!testOldJumpCarry && carriesOntoDrop(m, h, r, nn, jx, jz, d, rise)) { out.jumpsRefused.merge("carries onto a drop", 1, Integer::sum); if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = DROP; blockedRule = "a jump that carries past the top onto a drop"; blockedRise = rise; } break; }
                            edge = E_JUMP;
                        }
                        if (-rise > h.safeDrop && nn[2] == 0) { if (blockedBy == null || nn[7] > blockedBy[7]) { blockedBy = nn; blockedState = DROP; blockedRule = "a drop past the safe fall"; blockedRise = rise; } break; }
                        double cost = len * ((1 + (nn[2] > 0 ? 1 : ask.wetEdge && nn[10] > 0 ? WET_EDGE : 0) * ask.swim + Math.min(4, nn[3]) * ask.leaf) * (nn[12] > 0 ? PATH_FACTOR : 1) + nn[11]) + len * ask.pull * nn[8] + (nn[9] * ask.side < 0 ? len * ask.sideCost : 0) + (edge == E_JUMP ? 2.0 : 0) + Math.max(0, -rise - 1) * 0.5
                                + (nn[8] > ask.half ? len * STRAY_COST * (nn[8] - ask.half) : 0);   // 1.3.0 2D: out past the width costs a little more each block
                        relax(best, open, kk, k, g + cost, edge, rise, left);
                        // 1.3.0: from land into water, the swim stays an option, and a jump across the water onto land beyond is looked for too (below).
                        if (!testOldWaterJump && n[2] == 0 && nn[2] > 0) { crossing = true; continue; }
                        break;
                    }
                    // A hop: over 1 to 2.5 blocks of gap, to footing no higher than a step and no lower than a safe drop.
                    if (len > 3.1) break;
                    if (st != OK) { if (st == DROP) continue; break; }
                    if (crossing && nn[2] > 0) continue;   // more of the water being jumped
                    if (len < 1.4) continue;
                    double rise = nn[1] - n[1];
                    // 1.3.0: across water onto land. Higher than a step is a jump, up to what this horse clears, taken off on the land behind the
                    // water (the latest take-off for this rise at a gallop reaches back past the gap), with the jump's own wood and far-side checks.
                    if (crossing && rise > h.step + 0.01) {
                        double[] to = takeOff(h, rise, CARRY_SPEED);
                        String why = rise > h.clear ? "past its jump" : !testOldOverhang && (n[15] < nn[1] + h.body - 0.01 || nn[15] < nn[1] + h.body - 0.01) ? "a ceiling over the jump" : Double.isNaN(to[0]) || to[1] < len - 0.25 ? "gap past its take-off" : treeInFlight(m, h, r, n, jx, jz, d) ? "wood in flight"
                                : !testOldJumpCarry && carriesOntoDrop(m, h, r, nn, jx, jz, d, rise) ? "carries onto a drop" : null;
                        if (why != null) { out.jumpsRefused.merge("across water: " + why, 1, Integer::sum); break; }
                        relax(best, open, kk, k, g + len * (1 + nn[11] + ask.pull * nn[8] + (nn[9] * ask.side < 0 ? ask.sideCost : 0)) + 3.0 + 2.0, E_JUMP, rise, left);
                        break;
                    }
                    if (rise > h.step + 0.01 || -rise > h.safeDrop || treeInFlight(m, h, r, n, jx, jz, d)) break;
                    if (!testOldOverhang && (nn[15] < Math.max(n[1], nn[1]) + h.body - 0.01 || n[15] < Math.max(n[1], nn[1]) + h.body - 0.01)) break;
                    relax(best, open, kk, k, g + len * (1 + nn[11] + ask.pull * nn[8] + (nn[9] * ask.side < 0 ? ask.sideCost : 0)) + 3.0, E_HOP, rise, left);
                    break;
                }
            }
        }
        if (debugSearch != null) { debugSearch.nodes = nodes; debugSearch.best = best; }   // offline harness only (RideRun planat)
        out.reachedArc = furthestArc;
        boolean onSpot = toSpot && goal != Long.MIN_VALUE;
        if (goal == Long.MIN_VALUE) goal = nearGoal;
        out.toSpot = toSpot && goal != Long.MIN_VALUE;
        if (goal == Long.MIN_VALUE) {
            // A mob in the way: the caller plans again without mobs to see whether the mob is all that stops it.
            if (blockedState == UNKNOWN) out.status = NO_LAND;
            else if (mobHit >= 0) out.status = MOB;
            else out.status = NO_WAY;
            out.mobHit = mobHit;
            out.whatState = blockedState;
            out.rule = out.expanded > ask.maxNodes ? blockedRule + " (search cap " + ask.maxNodes + " nodes)" : blockedRule;
            out.ruleRise = blockedRise;
            if (blockedBy != null) out.whatAt = new int[] {(int) blockedBy[4], (int) blockedBy[5], (int) blockedBy[6]};
            return out;
        }
        List<Long> chain = new ArrayList<>();
        for (long k = goal; k != Long.MIN_VALUE; k = Double.doubleToRawLongBits(best.get(k)[1])) chain.add(k);
        double along = 0; Point prev = null;
        double farSide = 0;
        for (int i = chain.size() - 1; i >= 0; i--) {
            long k = chain.get(i);
            double[] n = nodes.get(k), b = best.get(k);
            if (n[8] >= 0.75 && n[8] > farSide) { farSide = n[8]; out.side = (int) n[9]; }
            Point p = new Point();
            p.x = (int) (k >> 32) * G; p.z = (int) k * G;
            if (i == chain.size() - 1) { p.x = hx; p.z = hz; }
            p.floor = n[1]; p.water = n[2] > 0; p.arc = n[7]; p.off = n[8];
            p.edge = (int) b[2]; p.rise = b[3];
            p.margin = n[11]; p.path = n[12] > 0;
            int fl = (int) n[13];
            if ((fl & 1) != 0) out.nearWater++;
            if ((fl & 2) != 0) out.nearCliff++;
            if ((fl & 4) != 0) out.onCrops++;
            if ((fl & 8) != 0) out.nearBank++;
            if (p.path) out.onPath++;
            if (prev != null) along += Math.hypot(p.x - prev.x, p.z - prev.z);
            p.along = along;
            out.pts.add(p);
            prev = p;
        }
        if (onSpot && Math.hypot(prev.x - m.goalX, prev.z - m.goalZ) > 0.01) {   // the last grid node is up to 0.35 off: end on the stand point itself
            Point p = new Point();
            p.x = m.goalX; p.z = m.goalZ; p.floor = prev.floor; p.water = prev.water; p.arc = r.length; p.edge = E_WALK; p.rise = 0;
            p.along = prev.along + Math.hypot(p.x - prev.x, p.z - prev.z);
            out.pts.add(p);
        }
        out.status = GO;
        if (!testOldSmooth) straighten(m, r, h, ask, out, limit);
        return out;
    }

    /**
     * A plan that picks the better way round: the search costs paths on its grid, where two sides can tie while really differing
     * by several blocks, so when a Wide plan leaves the line the other side is planned too, and taken if it's truly shorter by
     * more than a tie and no rougher.
     */
    public static Plan planBest(Maker m, Route r, Horse h, Ask ask, double hx, double hy, double hz, boolean inWater, double arc) {
        Plan p = plan(m, r, h, ask, hx, hy, hz, inWater, arc);
        // A recording can turn right round and come back over its own ground. If trees shut the tip of that hairpin, the small arcStep
        // (which stops a search leaping hairpins for nothing) leaves no way at all. Only then may it cut across.
        if (p.status == NO_WAY && !testOldBend && ask.arcStep < HAIRPIN_STEP) {
            double step = ask.arcStep;
            ask.arcStep = HAIRPIN_STEP;
            Plan cut = plan(m, r, h, ask, hx, hy, hz, inWater, arc);
            ask.arcStep = step;
            return cut.status == GO ? cut : p;
        }
        if (!ask.bothSides || p.status != GO || p.side == 0) return p;
        double far = 0;
        for (Point q : p.pts) far = Math.max(far, q.off);
        if (far < BOTH_SIDES_FROM) return p;
        ask.onlySide = -p.side;
        Plan other = plan(m, r, h, ask, hx, hy, hz, inWater, arc);
        ask.onlySide = 0;
        return other.status == GO && rough(other) <= rough(p) && other.length() + SIDE_TIE < p.length() ? other : p;
    }

    private static final double BOTH_SIDES_FROM = 1.5, SIDE_TIE = 0.75;

    private static int rough(Plan p) { int n = 0; for (Point q : p.pts) if (q.water || q.edge != E_WALK) n++; return n; }

    static double swimExit(double[] n, double[] nn, double sink) {
        return n[2] > 0 ? nn[1] - n[1] : -1e9;   // a water node's floor is its surface
    }

    /**
     * True when the ground in that reach (straight on from the landing node, in the jump's direction) falls past this horse's
     * safe fall below the top, or has no floor: the horse would come down off the far side. Water there is a safe landing.
     */
    private static boolean carriesOntoDrop(Maker m, Horse h, Route r, double[] land, int jx, int jz, int[] d, double rise) {
        double[][] fl = flight(h.jumpPower, CARRY_SPEED);
        double[] t = takeOff(h, rise, CARRY_SPEED);
        if (Double.isNaN(t[0])) return false;
        double down = Double.NaN, peak = -1;
        for (double[] p : fl) { if (p[1] > peak) peak = p[1]; else if (p[1] < rise + 0.05) { down = p[0]; break; } }
        if (Double.isNaN(down)) return false;
        double reach = down - t[0], l = Math.hypot(d[0], d[1]);
        for (double s = 0.5; s <= reach + 0.01; s += 0.5) {
            double[] f = m.node(h, r, jx * 0.5 + d[0] / l * s, jz * 0.5 + d[1] / l * s, land[7]);
            if (f[0] == DROP) return true;
            if (f[0] == OK && f[2] == 0 && land[1] - f[1] > h.safeDrop) return true;
        }
        return false;
    }

    /** Would a full jump from this node to (jx, jz) come within reach of a tree's wood? Over the landing and the rest of the flight. */
    private static boolean treeInFlight(Maker m, Horse h, Route r, double[] from, int jx, int jz, int[] d) {
        if (testOldTrees) return false;
        double apex = from[1] + jumpHeight(h.jumpPower), l = Math.hypot(d[0], d[1]);
        for (double t = 0; t <= FLIGHT_REACH; t += 0.5) {
            double[] f = m.node(h, r, jx * 0.5 + d[0] / l * t, jz * 0.5 + d[1] / l * t, from[7]);
            if (f[7] < apex) return true;
        }
        return false;
    }

    private static final double FLIGHT_REACH = 3, STRAIGHT_MARGIN = 0.25, STEP_KEPT = 0.6;

    /**
     * The search walks a half-block grid in 8 directions, so a line at any other angle comes out as a staircase, and steering at
     * a point on it swings 2 to 5 degrees either way, the horse's fine weave. So the plan is pulled straight wherever a straight
     * line is clear with a margin. A jump, a hop, a change of water or a real step stays where it is.
     */
    private static void straighten(Maker m, Route r, Horse h, Ask ask, Plan p, double limit) {
        int n = p.pts.size();
        if (n < 3) return;
        boolean[] fixed = new boolean[n];
        for (int i = 1; i < n; i++) {
            Point a = p.pts.get(i - 1), b = p.pts.get(i);
            if (b.edge != E_WALK || a.water != b.water || Math.abs(b.floor - a.floor) > STEP_KEPT) fixed[i] = fixed[i - 1] = true;
        }
        Horse wider = new Horse();
        wider.half = h.half + STRAIGHT_MARGIN; wider.step = h.step; wider.clear = h.clear; wider.safeDrop = h.safeDrop; wider.body = h.body; wider.jumpPower = h.jumpPower;
        List<Point> kept = new ArrayList<>();
        kept.add(p.pts.get(0));
        int i = 0;
        while (i < n - 1) {
            int j = i + 1;
            while (!fixed[j] && j + 1 < n && clearStraight(m, r, h, wider, ask, p.pts.get(i), p.pts.get(j + 1), limit)) j++;
            kept.add(p.pts.get(j));
            i = j;
        }
        // Back to a point a block or so, on the line now drawn and at the real ground's height: the gait, the plan API and a hill all read heights off these.
        List<Point> out = new ArrayList<>();
        out.add(kept.get(0));
        double along = 0;
        double[] o = new double[2];
        for (int k = 1; k < kept.size(); k++) {
            Point a = kept.get(k - 1), b = kept.get(k), prev = a;
            double len = Math.hypot(b.x - a.x, b.z - a.z);
            int steps = b.edge == E_WALK ? (int) Math.floor(len) : 1;
            for (int s = 1; s < steps; s++) {
                double u = s / (double) steps;
                Point q = new Point();
                q.x = a.x + (b.x - a.x) * u; q.z = a.z + (b.z - a.z) * u; q.arc = a.arc + (b.arc - a.arc) * u;
                double[] f = m.node(h, r, q.x, q.z, q.arc);
                q.floor = f[0] == OK ? f[1] : prev.floor;
                q.water = a.water;
                if (f[0] == OK && f.length > 10) { q.margin = f[9]; q.path = f[10] > 0; }
                r.project(q.x, q.floor, q.z, Math.max(0, q.arc - 4), Math.min(r.length, q.arc + 6), o);
                q.off = o[1];
                q.edge = E_WALK; q.rise = q.floor - prev.floor; q.along = along + len * u;
                out.add(q);
                prev = q;
            }
            along += len;
            b.along = along;
            out.add(b);
        }
        p.pts.clear();
        p.pts.addAll(out);
    }

    private static boolean clearStraight(Maker m, Route r, Horse h, Horse wider, Ask ask, Point a, Point b, double limit) {
        double len = Math.hypot(b.x - a.x, b.z - a.z), prev = a.floor, tol = Math.max(a.off, b.off) + ask.straightTol;
        double[] o = new double[2];
        for (double t = 0.25; t < len; t += 0.25) {
            double u = t / len, cx = a.x + (b.x - a.x) * u, cz = a.z + (b.z - a.z) * u, arc = a.arc + (b.arc - a.arc) * u;
            // The margin for what's in the way; the horse's own footprint for water, where a wider one would read land it isn't standing on.
            double[] f = m.node(h, r, cx, cz, arc), w = m.node(wider, r, cx, cz, arc);
            if (f[0] != OK || w[0] != OK || f[2] > 0 != a.water || ask.wetEdge && !a.water && w[8] > 0) return false;
            if (Math.abs(f[1] - prev) > STEP_KEPT) return false;
            if (f.length > 9 && f[9] > Math.max(a.margin, b.margin) + 0.01) return false;
            prev = f[1];
            r.project(cx, f[1], cz, Math.max(0, arc - 4), Math.min(r.length, arc + 6), o);
            if (o[1] > limit || o[1] > tol) return false;
            for (double[] mb : ask.mobs) if (Math.hypot(cx - mb[0], cz - mb[1]) < mb[2] + wider.half) return false;
        }
        return true;
    }

    /** One tick's turn toward target, in degrees: a small error is left alone and the rest eases in, so the horse holds a line instead of hunting it. */
    public static float steer(float yaw, float target, float rate) {
        float off = target - yaw;
        off -= 360F * (float) Math.floor((off + 180F) / 360F);
        if (testOldSmooth) return yaw + Math.max(-rate, Math.min(rate, off));
        if (Math.abs(off) < STEER_DEADBAND) return yaw;
        return yaw + Math.max(-rate, Math.min(rate, off * STEER_GAIN));
    }

    private static final float STEER_DEADBAND = 0.75F, STEER_GAIN = 0.5F;

    private static boolean ok(Map<Long, double[]> nodes, Maker m, Horse h, Route r, int jx, int jz, double[] from, double limit, Ask ask) {
        long kk = key(jx, jz);
        double[] nn = nodes.get(kk);
        if (nn == null) {
            double cx = jx * 0.5, cz = jz * 0.5;
            double[] o = new double[2];
            r.project(cx, from[1], cz, Math.max(0, from[7] - 4), Math.min(r.length, from[7] + ask.arcStep), o);
            double[] f = m.node(h, r, cx, cz, from[7]);
            nn = new double[] {f[0], f[1], f[2], f[3], f[4], f[5], f[6], o[0], o[1], sideOf(r, o[0], cx, cz), f.length > 8 ? f[8] : 0, f.length > 9 ? f[9] : 0, f.length > 10 ? f[10] : 0, f.length > 11 ? f[11] : 0, f.length > 12 ? f[12] : -1e9, f.length > 13 ? f[13] : NO_TREE};
            if (nn[8] > limit || nn[7] < ask.minArc || ask.onlySide != 0 && nn[8] >= 0.75 && nn[9] == -ask.onlySide) nn[0] = -1;
            else for (int i = 0; i < ask.mobs.length; i++) {
                double[] mb = ask.mobs[i];
                if (Math.hypot(cx - mb[0], cz - mb[1]) < mb[2] + h.half) { nn[0] = -2 - i; break; }
            }
            nodes.put(kk, nn);
        }
        return nn[0] == OK && Math.abs(nn[1] - from[1]) <= h.clear;
    }

    private static final double HAIRPIN_STEP = 6, EDGE_SWAY = 0.5, EDGE_GRACE = 0.25;

    private static void relax(Map<Long, double[]> best, PriorityQueue<double[]> open, long kk, long from, double g, int edge, double rise, double h) {
        double[] b = best.get(kk);
        if (b != null && b[0] <= g) return;
        best.put(kk, new double[] {g, Double.longBitsToDouble(from), edge, rise});
        open.add(new double[] {g + Math.max(0, h), Double.longBitsToDouble(kk)});
    }

    private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }

    // ---- smoothing at save: straighten only where the straighter line is clear ----

    /**
     * Drops points the line wobbles through, keeping every jump and landing, where the straight line between the points kept stays within
     * tol of the recording AND is clear for horse and rider all the way: no rise or drop the recording didn't make, nothing in the way,
     * nothing unread. Anything the recording went round stays gone round: the straight line through it fails the check, so the point stays.
     */
    public static Route smooth(Probe p, Horse h, Route r, double tol) {
        int n = r.size();
        if (n < 3) return r;
        Maker m = new Maker(p);
        boolean[] keep = new boolean[n];
        keep[0] = keep[n - 1] = true;
        for (int i = 1; i < n - 1; i++) if ((r.flags[i] & (Route.F_JUMP | Route.F_LAND)) != 0 || (r.flags[i] & Route.F_WATER) != (r.flags[i - 1] & Route.F_WATER)) keep[i] = true;
        int a = 0;
        while (a < n - 1) {
            int b = a + 1;
            // Reach as far as a clear, close straight line goes; never past a kept point.
            for (int c = a + 2; c < n; c++) {
                // Route.decode refuses a step over 64, so a longer straight would lose the whole recording.
                if (r.s[c] - r.s[a] > SMOOTH_SPAN || !within(r, a, c, tol) || !clearLine(m, h, r, a, c)) break;
                b = c;
                if (keep[c]) break;
            }
            keep[b] = true;
            a = b;
        }
        int k = 0;
        for (boolean q : keep) if (q) k++;
        double[] x = new double[k], y = new double[k], z = new double[k];
        byte[] f = new byte[k];
        for (int i = 0, j = 0; i < n; i++) if (keep[i]) { x[j] = r.x[i]; y[j] = r.y[i]; z[j] = r.z[i]; f[j++] = r.flags[i]; }
        return new Route(x, y, z, f);
    }

    private static final double SMOOTH_SPAN = 48;

    private static boolean within(Route r, int a, int c, double tol) {
        double vx = r.x[c] - r.x[a], vz = r.z[c] - r.z[a], l2 = vx * vx + vz * vz;
        for (int i = a + 1; i < c; i++) {
            double t = l2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((r.x[i] - r.x[a]) * vx + (r.z[i] - r.z[a]) * vz) / l2));
            if (Math.hypot(r.x[i] - (r.x[a] + vx * t), r.z[i] - (r.z[a] + vz * t)) > tol) return false;
        }
        return true;
    }

    /** Every quarter block along a to c: footing under the whole footprint, and no step the recording's own points didn't take there. */
    static boolean clearLine(Maker m, Horse h, Route r, int a, int c) {
        double len = Math.hypot(r.x[c] - r.x[a], r.z[c] - r.z[a]);
        double prevFloor = Double.NaN;
        double maxRise = 0, maxDrop = 0;
        for (int i = a + 1; i <= c; i++) { double d = r.y[i] - r.y[i - 1]; maxRise = Math.max(maxRise, d); maxDrop = Math.max(maxDrop, -d); }
        for (double t = 0; t <= len + 0.01; t += 0.25) {
            double u = len < 1e-9 ? 0 : t / len;
            double cx = r.x[a] + (r.x[c] - r.x[a]) * u, cz = r.z[a] + (r.z[c] - r.z[a]) * u;
            double arc = r.s[a] + (r.s[c] - r.s[a]) * u;
            double[] f = m.node(h, r, cx, cz, arc);
            if (f[0] != OK) return false;
            if (!Double.isNaN(prevFloor)) {
                double d = f[1] - prevFloor;
                if (d > Math.max(h.step, maxRise) + 0.05 || -d > Math.max(1.0, maxDrop) + 0.05) return false;
            }
            prevFloor = f[1];
        }
        return true;
    }

    /** A worked check on a made-up world, run once at start-up: null when right, otherwise what went wrong. */
    public static String selfCheck() {
        if (!Banks.testOldBanks) {   // 1.3.8 BK: a dry stall never arms the swim give-up; one at a bank does, and it expires 16 blocks on unswum
            Banks dry = new Banks();
            for (int t = 0; t < 200; t++) dry.tick(t, 10, false, () -> false);
            if (dry.stalls != 0 || dry.dryStalls == 0) return "banks: a dry stall armed the swim give-up (" + dry.stalls + ")";
            Banks bank = new Banks();
            for (int t = 0; t < 60; t++) bank.tick(t, 10, false, () -> true);
            Ask probeAsk = new Ask(); probeAsk.swim = 3; bank.apply(probeAsk);
            if (bank.stalls != 1 || probeAsk.swim != 0.5) return "banks: a stall at a bank didn't arm (" + bank.stalls + ", swim " + probeAsk.swim + ")";
            for (int t = 60; t < 100; t++) bank.tick(t, 10 + (t - 60) * 0.5, false, () -> true);
            Ask after = new Ask(); after.swim = 3; bank.apply(after);
            if (bank.expiries != 1 || after.swim != 3) return "banks: the give-up didn't expire 16 blocks on (" + bank.expiries + ", swim " + after.swim + ")";
        }
        // Flat ground at y 64 (blocks at 63), a 2-high bank across the line at x 20 (blocks at 64 and 65), a tree trunk on the line at x 10.
        Probe p = (x, y, z) -> {
            if (y <= 63) return code(SOLID, 1);
            if (x == 10 && (z == 0 || z == -1) && y <= 70) return code(SOLID, 1);
            if (x >= 20 && y <= 65) return code(SOLID, 1);
            return code(AIR, 0);
        };
        int n = 41;
        double[] x = new double[n], y = new double[n], z = new double[n];
        for (int i = 0; i < n; i++) { x[i] = i + 0.5; y[i] = i < 20 ? 64 : 66; z[i] = 0; }
        Route r = new Route(x, y, z, new byte[n]);
        Horse h = new Horse().withJump(0.7);
        if (h.clear < 2.0) return "jump clear " + h.clear;
        Maker m = new Maker(p);
        Ask ask = new Ask(); ask.half = 3; ask.ahead = 25;
        Plan pl = plan(m, r, h, ask, 0.5, 64, 0, false, 0);
        if (pl.status != GO) return "plan " + pl.status;
        int jumps = 0; double worst = 0;
        for (Point q : pl.pts) { if (q.edge == E_JUMP) jumps++; worst = Math.max(worst, q.off); }
        if (jumps != 1) return "jumps " + jumps;
        if (worst < 1.0) return "didn't go round the trunk";
        double[] t = takeOff(h, 2.0, 0.33);
        if (Double.isNaN(t[0]) || t[0] <= 0) return "take-off";
        // Trail mode with the bank too high for this horse: no way, and the bank named.
        Horse weak = new Horse().withJump(0.45);
        Plan no = plan(new Maker(p), r, weak, ask, 0.5, 64, 0, false, 0);
        if (no.status != NO_WAY || no.whatState != TOO_HIGH) return "weak horse " + no.status + " " + no.whatState;
        // Smoothing never cuts through the trunk: a line that went round it keeps its corner.
        double[] sx = {0.5, 8.5, 10.5, 12.5, 30.5}, sy = {64, 64, 64, 64, 66}, sz = {0.5, 0.5, 2.5, 0.5, 0.5};
        Route round = new Route(sx, sy, sz, new byte[5]);
        Route sm = smooth(p, h, round, 3);
        // Magma 3x3 on a flat line (5a HZ): go round with the footprint and its margin clear of it, and never hop on flat ground.
        Probe hot = (bx, by, bz) -> by <= 63 ? (bx >= 9 && bx <= 11 && bz >= -1 && bz <= 1 && by == 63 ? code(HARM, 0) : code(SOLID, 1)) : code(AIR, 0);
        double[] fx = new double[n], fy = new double[n], fz = new double[n];
        for (int i = 0; i < n; i++) { fx[i] = i + 0.5; fy[i] = 64; fz[i] = 0.5; }
        Plan hp = plan(new Maker(hot), new Route(fx, fy, fz, new byte[n]), h, ask, 0.5, 64, 0.5, false, 0);
        if (hp.status != GO) return "magma: plan " + hp.status;
        for (Point q : hp.pts) {
            if (q.edge != E_WALK) return "magma: a jump or hop on flat ground";
            double nx = Math.max(9, Math.min(12, q.x)), nz = Math.max(-1, Math.min(2, q.z));
            if (Math.hypot(q.x - nx, q.z - nz) < h.half + HARM_MARGIN - 0.01) return "magma: footprint at the edge";
        }
        // A log the line rides across is a floor.
        Horse strong = new Horse().withJump(1.0);
        Probe branch = (bx, by, bz) -> by <= 63 ? code(SOLID, 1) : bx >= 10 && bx <= 11 && bz >= -1 && bz <= 0 && by == 65 ? code(TREE, 1) : code(AIR, 0);
        Route flatLine = new Route(fx, fy, fz, new byte[n]);
        Plan bp = plan(new Maker(branch), flatLine, strong, ask, 0.5, 64, 0.5, false, 0);
        if (!testOldTrees) {
            if (bp.status != GO) return "branch: plan " + bp.status;
            for (Point q : bp.pts) if (q.edge != E_WALK || q.floor > 64.5) return "branch: climbed it";
            Probe bridge = (bx, by, bz) -> by == 63 ? code(LOG, 1) : by < 63 ? code(AIR, 0) : code(AIR, 0);
            if (plan(new Maker(bridge), flatLine, h, ask, 0.5, 64, 0.5, false, 0).status != GO) return "log bridge the line rides";
        }
        // Wide goes round it on land inside its 8; Trail, its line locked and a corridor too narrow to round it, swims.
        Probe pool = (bx, by, bz) -> {
            if (bx >= 8 && bx <= 13 && bz >= -2 && bz <= 2 && by >= 62 && by <= 63) return code(WATER, 0.89);
            return by <= 63 ? code(SOLID, 1) : code(AIR, 0);
        };
        Ask wideAsk = routeAsk(true); wideAsk.ahead = 25;
        Plan wp = plan(new Maker(pool), flatLine, h, wideAsk, 0.5, 64, 0.5, false, 0);
        if (wp.status != GO) return "pool, Wide: plan " + wp.status;
        if (!testOldWide) for (Point q : wp.pts) if (q.water) return "pool, Wide: swam with land in view";
        Ask trailAsk = routeAsk(false); trailAsk.ahead = 25;
        Plan tp = plan(new Maker(pool), flatLine, h, trailAsk, 0.5, 64, 0.5, false, 0);
        boolean swam = false;
        for (Point q : tp.pts) swam |= q.water;
        // 1.3.0 2C: one width, so a (locked) Trail route takes the land way round as Wide does; the old 3-wide Trail swam the pool.
        if (testOldWidth ? (tp.status != GO || !swam) : (tp.status != GO || swam)) return "pool, Trail: status " + tp.status + " swam " + swam + (testOldWidth ? " (old widths)" : " (one width)");
        // 1.3.0 2C: a 1-deep strip across the old Wide corridor (z -9..9), land beside it out to 14, nothing past 14. Wide at 8 has no
        // land way and swims; one width (ONE_HALF) takes the land beside it.
        Probe strip = (bx, by, bz) -> {
            if (bz < -14 || bz > 14) return code(AIR, 0);
            if (bx >= 8 && bx <= 20 && bz >= -9 && bz <= 9 && by == 63) return code(WATER, 0.89);
            return by <= 63 ? code(SOLID, 1) : code(AIR, 0);
        };
        for (double half : new double[] {8, ONE_HALF}) {
            Ask sa = routeAsk(true); sa.half = half; sa.ahead = 25;
            Plan sp = plan(new Maker(strip), flatLine, h, sa, 0.5, 64, 0.5, false, 0);
            boolean wet = false;
            for (Point q : sp.pts) wet |= q.water;
            if (sp.status != GO) return "strip, half " + half + ": plan " + sp.status;
            if (half < 9 && !wet) return "strip, half 8: a land way found inside 8 (the pad has none)";
            if (half > 9 && wet) return "strip, one width " + half + ": swam with land beside it";
        }
        // 1.3.0: a spit at the water's level, a 2-block gap of water, then a one-block walkway 1.1 above the spit over deep water. The
        // plan jumps the gap onto the walkway and stays dry; with the old search (no jump across water) every plan swims.
        Probe walk = (bx, by, bz) -> {
            if (bx <= 9) return by <= 62 ? code(SOLID, 1) : by == 63 ? code(SOLID, 0.9) : code(AIR, 0);
            if (bx >= 12 && bz == 0 && by >= 58 && by <= 64) return code(SOLID, 1);
            if (by == 63) return code(WATER, 0.89);
            if (by >= 58 && by < 63) return code(WATER, 1);
            return by < 58 ? code(SOLID, 1) : code(AIR, 0);
        };
        boolean wasWj = testOldWaterJump;
        try {
            for (boolean old : new boolean[] {false, true}) {
                testOldWaterJump = old;
                Ask wa2 = routeAsk(true); wa2.ahead = 25;
                Plan wkp = plan(new Maker(walk), flatLine, h, wa2, 2.5, 63.9, 0.5, false, 2);
                boolean wwet = false, wjump = false;
                for (Point q : wkp.pts) { wwet |= q.water; wjump |= q.edge == E_JUMP; }
                if (!old && (wkp.status != GO || wwet || !wjump)) return "walkway: status " + wkp.status + ", wet " + wwet + ", jump " + wjump + " (a jump across the gap onto it, dry)";
                if (old && wkp.status == GO && !wwet) return "walkway, old search: stayed dry without a jump across water";
            }
        } finally { testOldWaterJump = wasWj; }
        // The strict search stops; the plan cuts across the hairpin.
        Probe tipShut = (bx, by, bz) -> by <= 63 ? code(SOLID, 1) : by <= 72 && bx >= 18 ? code(SOLID, 1) : code(AIR, 0);
        Route pin = new Route(new double[] {0.5, 20.5, 6.5, 6.5}, new double[] {64, 64, 64, 64}, new double[] {0.5, 0.5, 0.5, 40.5}, new byte[4]);
        Maker pinM = new Maker(tipShut);
        if (plan(pinM, pin, h, routeAsk(true), 5.5, 64, 0.5, false, 5).status == GO) return "hairpin: the strict search got past a shut tip";
        if (!testOldBend && planBest(pinM, pin, h, routeAsk(true), 5.5, 64, 0.5, false, 5).status != GO) return "hairpin: no cut across a shut tip";
        Plan ep = plan(new Maker(pool), flatLine, h, wideAsk, 0.5, 64, 8.5, false, 0);
        if (!testOldLimit && ep.status == GO) for (Point q : ep.pts) if (q.off > 8.5 + EDGE_GRACE + 0.01) return "edge: planned out to " + q.off;
        Probe open =(bx, by, bz) -> by <= 63 ? code(SOLID, 1) : code(AIR, 0);
        double[] ax = new double[n], ay = new double[n], az = new double[n];
        for (int i = 0; i < n; i++) { ax[i] = i + 0.5; ay[i] = 64; az[i] = i * 0.37 + 0.5; }
        Plan sp = plan(new Maker(open), new Route(ax, ay, az, new byte[n]), h, ask, 0.5, 64, 0.5, false, 0);
        if (sp.status != GO) return "straight: plan " + sp.status;
        if (!testOldSmooth && sp.bend(0, sp.length()) > 3) return "straight: a plan on an open line bends " + sp.bend(0, sp.length());
        int ln = 40;
        double[] lx = new double[ln], ly = new double[ln], lz = new double[ln];
        for (int i = 0; i < ln; i++) { lx[i] = i * 5 + 0.5; ly[i] = 64; lz[i] = 0.5; }
        if (Route.decode(smooth(open, h, new Route(lx, ly, lz, new byte[ln]), 1.5).encode()) == null) return "smoothing made a line the codec refuses";
        if (!testOldRails) {
            Probe river = (bx, by, bz) -> bz >= 3 && bz <= 8 && (by == 63 || by == 62) ? code(WATER, 0.89) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
            double[] rz = new double[n];
            for (int i = 0; i < n; i++) rz[i] = 1.5;
            Plan rp = plan(new Maker(river), new Route(fx, fy, rz, new byte[n]), h, routeAsk(true), 0.5, 64, 1.5, false, 0);
            if (rp.status != GO) return "rails, river: plan " + rp.status;
            for (Point q : rp.pts) if (q.along > 14 && q.z + h.half > 3 - WATER_MARGIN + 0.3) return "rails, river: " + String.format("%.2f", 3 - q.z - h.half) + " from the water";
            Probe cliff = (bx, by, bz) -> bz >= 3 ? code(AIR, 0) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
            // From where a ride settles (each plan starts at the horse): the plan holds 3 from the edge rather than drifting back in.
            Plan kp = plan(new Maker(cliff), new Route(fx, fy, rz, new byte[n]), h, routeAsk(true), 0.5, 64, -0.6, false, 0);
            if (kp.status != GO) return "rails, cliff: plan " + kp.status;
            for (Point q : kp.pts) if (q.along > 2 && 3 - (q.z + h.half) < CLIFF_MARGIN - 0.4) return "rails, cliff: " + String.format("%.2f", 3 - q.z - h.half) + " from the edge";
            Probe field =(bx, by, bz) -> by == 63 && bx >= 12 && bx <= 22 && bz >= -3 && bz <= 3 ? code(FARM, 0.9375) : by == 64 && bx >= 12 && bx <= 22 && bz >= -3 && bz <= 3 ? code(CROP, 0) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
            Plan cp = plan(new Maker(field), flatLine, h, routeAsk(true), 0.5, 64, 0.5, false, 0);
            if (cp.status != GO || cp.onCrops > 0) return "rails, crops: status " + cp.status + ", on crops " + cp.onCrops;
            Probe lane = (bx, by, bz) -> by == 63 && bx >= 12 && bx <= 22 && bz >= -3 && bz <= 3 ? code(bz == 0 ? PATH : FARM, 0.9375) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
            Plan lp = plan(new Maker(lane), flatLine, h, routeAsk(true), 0.5, 64, 0.5, false, 0);
            if (lp.status != GO || lp.onCrops > 0 || lp.onPath < 5) return "rails, a path through a field: status " + lp.status + ", on crops " + lp.onCrops + ", on the path " + lp.onPath;
        }
        // The old rule (0.6) refuses both.
        for (double bankTop : new double[] {0.75, 1.0}) {
            Probe ch = (bx, by, bz) -> {
                if (bx >= 5 && bx <= 13) return by == 62 || by == 63 ? code(WATER, 0.89) : by < 62 ? code(SOLID, 1) : code(AIR, 0);
                if (bx >= 14) return by < 64 ? code(SOLID, 1) : by == 64 ? code(SOLID, bankTop) : code(AIR, 0);
                return by <= 63 ? code(SOLID, 1) : code(AIR, 0);
            };
            double[] cy = new double[n];
            for (int i = 0; i < n; i++) cy[i] = i < 5 ? 64 : i < 14 ? 63.89 : 64 + bankTop;
            Plan xp = plan(new Maker(ch), new Route(fx, cy, fz, new byte[n]), h, routeAsk(false), 8.5, 62.9, 0.5, true, 8);
            boolean high = bankTop > 0.9;
            if (!testOldExit && high && xp.status == GO) return "swim exit: planned out onto a bank +1.11 over the surface";
            if (!testOldExit && !high && xp.status != GO) return "swim exit: no way out onto a bank +0.86 over the surface, " + xp.rule;
            if (testOldExit && xp.status == GO) return "swim exit (old rule): planned out onto +" + (high ? "1.11" : "0.86");
        }
        // The swim keeps clear of it.
        if (!testOldSwimMargin) {
            Probe lake = (bx, by, bz) -> bz == -1 && bx >= 5 && bx <= 35 && by == 64 ? code(SOLID, 1) : by >= 58 && by <= 63 ? code(WATER, 0.89) : by < 58 ? code(SOLID, 1) : code(AIR, 0);
            double[] lakeY = new double[n];
            for (int i = 0; i < n; i++) lakeY[i] = 63.89;
            Plan mp = plan(new Maker(lake), new Route(fx, lakeY, fz, new byte[n]), h, routeAsk(true), 2.5, 62.9, 0.5, true, 2);
            if (mp.status != GO) return "swim margin: no way along the strip, " + mp.rule;
            for (Point q : mp.pts) if (q.x > 6 && q.x < 34 && q.z - h.half < SWIM_MARGIN - 0.55) return "swim margin: " + String.format("%.2f", q.z - h.half) + " from the strip";
        }
        Probe ridge = (bx, by, bz) -> bx == 20 ? (by <= 65 ? code(SOLID, 1) : code(AIR, 0)) : bx > 20 ? (by <= 57 ? code(SOLID, 1) : code(AIR, 0)) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
        double[] gy = new double[n];
        for (int i = 0; i < n; i++) gy[i] = i < 20 ? 64 : i == 20 ? 66 : 58;
        Plan gp = plan(new Maker(ridge), new Route(fx, gy, fz, new byte[n]), h, routeAsk(false), 0.5, 64, 0.5, false, 0);
        boolean jumpsRidge = false;
        for (Point q : gp.pts) jumpsRidge |= q.edge == E_JUMP;
        if (!testOldJumpCarry && jumpsRidge) return "carry: jumped a one-wide ridge with a drop past the safe fall behind it";
        if (testOldJumpCarry && !jumpsRidge) return "carry (old rule): the ridge wasn't jumped, status " + gp.status;
        Probe underBranch = (bx, by, bz) -> by <= 63 ? code(SOLID, 1) : by == 66 && bx <= 3 && bz >= -10 && bz <= 10 ? code(TREE, 1) : code(AIR, 0);
        double[] by64 = new double[n];
        for (int i = 0; i < n; i++) by64[i] = 64;
        Plan ubp = plan(new Maker(underBranch), new Route(fx, by64, fz, new byte[n]), h, routeAsk(true), 2.5, 64, 0.5, false, 2);
        if (!testOldStartCell && (ubp.status != GO || !ubp.escaped)) return "start cell: no way out from under a branch at +2, " + ubp.rule;
        if (testOldStartCell && ubp.status == GO) return "start cell (old rule): planned out from under a branch at +2";
        // A trunk is a wall: no plan goes through it, escape or not.
        Probe trunk = (bx, by, bz) -> by <= 63 ? code(SOLID, 1) : bz >= -10 && bz <= 10 && (bx == 4 && by <= 70 || by == 66 && bx <= 3) ? code(TREE, 1) : code(AIR, 0);
        Plan trp = plan(new Maker(trunk), new Route(fx, by64, fz, new byte[n]), h, routeAsk(true), 2.5, 64, 0.5, false, 2);
        if (!testOldTrunkRoom && trp.status == GO) return "trunk: planned through a trunk from the ground up, nodes " + trp.expanded;
        if (testOldTrunkRoom && trp.status != GO) return "trunk (old rule): refused the trunk, " + trp.rule;
        // Those stay open, so it still plans out from under the branch along the line; the second row stands beside it. With them marked
        // (1.2.3) the start reads as a wall, the escape is off, and every cell under the branch is refused.
        Maker smk = new Maker(underBranch);
        int under = 0, kept = 0;
        for (int[] c : stuckMarks(2.5, 0.5, 0, 1, h.half)) { if (c[2] == 1) under++; if (c[2] == 0 || testOldMarkUnder) { smk.nogo(c[0], c[1]); kept++; } }
        if (under == 0 || kept == 0) return "stuck marks: geometry, " + under + " under the horse, " + kept + " marked";
        Plan mkp = plan(smk, new Route(fx, by64, fz, new byte[n]), h, routeAsk(true), 2.5, 64, 0.5, false, 2);
        if (!testOldMarkUnder && (mkp.status != GO || !mkp.escaped)) return "stuck marks: no way out from under the branch after marking, " + mkp.rule + ", nodes " + mkp.expanded;
        if (testOldMarkUnder && mkp.status == GO) return "stuck marks (old rule): planned out with its own columns marked";
        if (!testOldMarkUnder) {
            boolean oldLift = testOldMarkLift;
            Probe mlOpen = (px, py, pz) -> py <= 63 ? code(SOLID, 1) : code(AIR, 0);
            try {
                for (boolean ctl : new boolean[] {false, true}) {
                    testOldMarkLift = ctl;
                    Maker dm = new Maker(mlOpen);
                    for (int mx = (int) Math.floor(2.5 - h.half + 0.02); mx <= (int) Math.floor(2.5 + h.half - 0.02); mx++) for (int mz = (int) Math.floor(0.5 - h.half + 0.02); mz <= (int) Math.floor(0.5 + h.half - 0.02); mz++) dm.nogo(mx, mz);
                    dm.nogo(5, 0); dm.nogo(5, -1);   // and one ahead, which stays
                    Plan dp = plan(dm, new Route(fx, by64, fz, new byte[n]), h, routeAsk(true), 2.5, 64, 0.5, false, 2);
                    if (!ctl && (dp.status != GO || dm.nogoCount() != 2)) return "stuck marks: a horse over its own marks didn't plan on (" + dp.rule + ", nodes " + dp.expanded + ", marks left " + dm.nogoCount() + ")";
                    if (ctl && dp.status == GO) return "stuck marks (control): planned on over its own marks with the lift off";
                }
            } finally { testOldMarkLift = oldLift; }
        }
        Horse bel = new Horse().withJump(1.2);
        double[] to3 = takeOff(bel, 3.0, 0.415);
        double tgt = Double.isNaN(to3[0]) ? 0.3 : Math.min(to3[1], to3[0] + 0.4), runUp = 0.415 * 12;   // speed x (CHARGE + 1), CHARGE 11 from 1.3.0
        if (!lateFace(2.6, runUp, tgt, false, 0.415)) return "late face: a +3 face 2.6 ahead at full speed read in time (take-off " + String.format("%.1f", tgt) + ")";
        if (lateFace(7.5, runUp, tgt, false, 0.415)) return "late face: a +3 face 7.5 ahead at full speed read late (take-off " + String.format("%.1f", tgt) + ")";
        if (lateFace(0.4, 0, 0.3, false, 0.02) || lateFace(1.0, runUp, tgt, true, 0.415)) return "late face: a standing horse or a gap hop read late";
        // 1.3.2: the jump model against the tops measured (0.7: 2.9, 0.85: 4.0, 1.2: 7.2), within 0.1.
        if (Math.abs(jumpHeight(0.7) - 2.9) > 0.1 || Math.abs(jumpHeight(0.85) - 4.0) > 0.1 || Math.abs(jumpHeight(1.2) - 7.2) > 0.1)
            return "jump model: tops " + String.format("%.2f %.2f %.2f", jumpHeight(0.7), jumpHeight(0.85), jumpHeight(1.2)) + " against 2.9 4.0 7.2 measured";
        // 1.3.2 JG: a gap hop is sized to its landing: the Belgian at full speed over a 3-block gap onto +1 charges less than full, and falls
        // no further than its safe drop from the top.
        {
            Horse bh = new Horse().withJump(1.2); bh.half = 0.8; bh.safeDrop = 5.5;
            // 1.3.6: the L2 birch slab (about 2.8 onto +1): at 6.7 b/s 4 key ticks, at 5.1 b/s 5.
            boolean ohf = testOldHopFlight;
            try {
                testOldHopFlight = true; int ko = hopCharge(bh, 1.0, 2.8, 0.335, 11); testOldHopFlight = false;
                int kn = hopCharge(bh, 1.0, 2.8, 0.335, 11), ks = hopCharge(bh, 1.0, 2.8, 0.255, 11);
                if (ko != 3 || kn != 4 || ks != 5) return "hop flight: the L2 birch-slab hop took " + kn + " key ticks at 6.7 b/s and " + ks + " at 5.1 (wanted 4 and 5), the 1.3.2 model " + ko + " (wanted 3)";
            } finally { testOldHopFlight = ohf; }
            int k = hopCharge(bh, 1.0, 3.0, 0.345, 11);
            double top = jumpHeight(1.2 * chargeScale(k));
            if (k >= 10 || top - 1.0 > bh.safeDrop) return "hop charge: the Belgian over 3 onto +1 at 6.9 b/s took " + k + " key ticks (top " + String.format("%.1f", top) + ")";
        }
        // 1.3.0 S4: vanilla's riding charge, in key ticks held. 10 is full only on a float edge (90.000004), 11 and 12 are full, 9 is
        // 0.756, 13 falls off again. Replay holds CHARGE = 11.
        if (chargeScale(11) != 1f || chargeScale(12) != 1f || Math.abs(chargeScale(9) - 0.7556f) > 0.001f || chargeScale(13) >= 1f)
            return "charge: the riding jump scale table is off (9 " + chargeScale(9) + ", 11 " + chargeScale(11) + ", 12 " + chargeScale(12) + ", 13 " + chargeScale(13) + ")";
        // Swimming from 2 along, the swim's longer look reaches it and lands there inside the corridor; the old 24 look ends its plan in
        // the water.
        Probe reach = (bx, by, bz) -> by == 64 && bx >= 28 && bz >= 2 && bz <= 8 ? code(SOLID, 0.5) : by >= 58 && by <= 63 ? code(WATER, 0.89) : by < 58 ? code(SOLID, 1) : code(AIR, 0);
        double[] swimY = new double[n];
        for (int i = 0; i < n; i++) swimY[i] = 63.89;
        Ask wa = routeAsk(true);
        swimAsk(wa);
        Plan swp = plan(new Maker(reach), new Route(fx, swimY, fz, new byte[n]), h, wa, 2.5, 62.9, 0.5, true, 2);
        boolean landed = swp.status == GO && !swp.pts.isEmpty() && !swp.pts.get(swp.pts.size() - 1).water;
        double out = 0;
        for (Point q : swp.pts) out = Math.max(out, Math.abs(q.off));
        if (!testOldSwimReach && (!landed || out > 8.5)) return "swim reach: no landing on the bank 2 to 8 off within the longer look, status " + swp.status + ", out " + String.format("%.1f", out) + ", " + swp.rule;
        if (testOldSwimReach && landed) return "swim reach (old rule): landed within the 24 look";
        // With the old cache it still reads flat. (The changed mark is in a far corner, so nothing else the checks read is touched.)
        final int[] setOn = {0};
        Probe chg = (bx, by, bz) -> bx == 30000 && bz == 30000 && by == 64 && setOn[0] == 1 ? code(SOLID, 1) : by <= 63 ? code(SOLID, 1) : code(AIR, 0);
        double[] cy = new double[n], cx = new double[n], cz = new double[n];
        for (int i = 0; i < n; i++) { cx[i] = 29990 + i; cy[i] = 64; cz[i] = 30000.5; }
        Route chLine = new Route(cx, cy, cz, new byte[n]);
        Maker cm = new Maker(chg);
        double before = cm.node(h, chLine, 30000.5, 30000.5, 10)[1];
        setOn[0] = 1;
        columnChanged(30000, 30000);
        double after = cm.node(h, chLine, 30000.5, 30000.5, 10)[1];
        if (!testOldCache && after - before < 0.9) return "cache: a block set on a cached column wasn't read (floor " + before + " then " + after + ")";
        if (testOldCache && after != before) return "cache (old rule): the cached column was read again";
        // A small error is left alone, a large one eases in within the rate, either way round the wrap.
        if (!testOldSmooth && (steer(10F, 10.4F, 14F) != 10F || steer(179F, -179F, 14F) <= 179F || steer(0F, 90F, 14F) != 14F)) return "steer";
        if (sm.size() >= round.size()) return "smoothing kept every point";
        for (int i = 1; i < sm.size(); i++) {
            double vx = sm.x[i] - sm.x[i - 1], vz = sm.z[i] - sm.z[i - 1], l2 = vx * vx + vz * vz;
            double u = Math.max(0, Math.min(1, ((10.5 - sm.x[i - 1]) * vx + (0 - sm.z[i - 1]) * vz) / l2));
            if (Math.hypot(10.5 - (sm.x[i - 1] + vx * u), sm.z[i - 1] + vz * u) < 1.6) return "smoothing cut the trunk";
        }
        String oh = overhangCheck();
        if (oh != null) return oh;
        String th = thinCheck();
        return th != null ? th : coverCheck();
    }

    /**
     * 1.3.4 the overhang reading, on made-up columns (ground blocks to y 63, so the floor is 64; body 3.05, a Belgian's with
     * rider) and three plans along a straight line at 64. Never a position in the words.
     */
    static String thinCheck() {
        boolean old = testOldThinEscape;
        Horse b = new Horse().withJump(1.2); b.half = 0.8; b.safeDrop = 5.5; b.body = 3.05;
        // Bamboo 4 tall in the row z = 1, x 0 to 40; the horse at z 1.4 (its footprint z 0.6..2.2 takes in the bamboo row), the line along z 3.5.
        Probe p = (x, y, z) -> y <= 63 ? code(SOLID, 1) : z == 1 && x >= 0 && x <= 40 && y <= 67 ? code(THIN, 1.5) : code(AIR, 0);
        int n = 41; double[] lx = new double[n], ly = new double[n], lz = new double[n];
        for (int i = 0; i < n; i++) { lx[i] = i + 0.5; ly[i] = 64; lz[i] = 3.5; }
        Route line = new Route(lx, ly, lz, new byte[n]);
        Ask ask = new Ask(); ask.half = 4; ask.ahead = 20;
        try {
            testOldThinEscape = false;
            Plan pl = plan(new Maker(p), line, b, ask, 10.5, 64, 1.5, false, 10);
            if (pl.status != GO || !pl.thinEscaped) return "thin: a horse beside bamboo, its footprint over the stalk's block, planned " + (pl.status == GO ? "go without the escape" : "status " + pl.status + " (" + pl.rule + ", nodes " + pl.expanded + ")");
            testOldThinEscape = true;
            Plan pc = plan(new Maker(p), line, b, ask, 10.5, 64, 1.5, false, 10);
            if (pc.status == GO) return "thin (control): planned out with the escape off";
            // Fences stay walls: the same row as a fence never escapes.
            testOldThinEscape = false;
            Probe f = (x, y, z) -> y <= 63 ? code(SOLID, 1) : z == 1 && x >= 0 && x <= 40 && y <= 64 ? code(BARRIER, 1.5) : code(AIR, 0);
            Plan pf = plan(new Maker(f), line, b, ask, 10.5, 64, 1.5, false, 10);
            if (pf.thinEscaped) return "thin: a fence was escaped as a narrow solid";
            // A narrow branch at the horse's legs (a Dynamic Trees branch, radius under 4) escapes the same way; a full-width one (a trunk) never.
            Probe nb = (x, y, z) -> y <= 63 ? code(SOLID, 1) : z == 1 && x >= 0 && x <= 40 && y == 65 ? code(TREE, 1) | NARROW : code(AIR, 0);
            Plan pn = plan(new Maker(nb), line, b, ask, 10.5, 64, 1.5, false, 10);
            if (pn.status != GO || !pn.thinEscaped) return "thin: a horse beside a narrow branch planned " + (pn.status == GO ? "go without the escape" : "status " + pn.status + " (" + pn.rule + ", nodes " + pn.expanded + ")");
            Probe wb = (x, y, z) -> y <= 63 ? code(SOLID, 1) : z == 1 && x >= 0 && x <= 40 && y == 65 ? code(TREE, 1) : code(AIR, 0);
            Plan pw = plan(new Maker(wb), line, b, ask, 10.5, 64, 1.5, false, 10);
            if (pw.thinEscaped) return "thin: a full-width tree part was escaped as a narrow one";
            return null;
        } finally { testOldThinEscape = old; }
    }

    /**
     * A +4 bank, its lip 3.0 over the ground by the bank and 4.0 further out; a Belgian under it plans out; the lip's top by the
     * bank reads as a floor, not a ceiling.
     */
    static String coverCheck() {
        boolean oc = testOldCoverEscape, os = testOldStepCeil, oo = testOldOverhang;
        testOldOverhang = false;
        Horse b = new Horse().withJump(1.2); b.half = 0.79; b.safeDrop = 5.5; b.body = 3.05; b.step = 1.2;
        Probe p = (x, y, z) -> y <= 63 || x >= 12 && y <= 67 || x >= 10 && x <= 11 && y == 67 || x >= 8 && x <= 9 && y == 68 ? code(SOLID, 1) : code(AIR, 0);
        int n = 31; double[] lx = new double[n], ly = new double[n], lz = new double[n];
        for (int i = 0; i < n; i++) { lx[i] = 10 + i; ly[i] = 64 + (10 + i >= 12 ? 4 : 0); lz[i] = 0.5; }
        Route line = new Route(lx, ly, lz, new byte[n]);
        try {
            testOldCoverEscape = false; testOldStepCeil = false;
            Plan pl = planBest(new Maker(p), line, b, routeAsk(true), 10.0, 64, 0.5, false, 0);
            if (!pl.coverEscaped || pl.expanded <= 1) return "cover: a Belgian under a lip 3.0 over the hooves didn't plan out (escaped " + pl.coverEscaped + ", nodes " + pl.expanded + ", " + pl.rule + ")";
            for (Point q : pl.pts) if (q.edge == E_JUMP && q.x < 12) return "cover: planned a jump from under the lip";
            testOldCoverEscape = true; testOldStepCeil = true;
            Plan pc = planBest(new Maker(p), line, b, routeAsk(true), 10.0, 64, 0.5, false, 0);
            if (pc.expanded > 1) return "cover (control): the old read planned out, nodes " + pc.expanded;
            testOldCoverEscape = false; testOldStepCeil = false;
            double[] top = new Maker(p).node(b, line, 9.5, 0.5, 0);
            if (top[0] != OK || Math.abs(top[1] - 69) > 1e-6) return "cover: the lip's top by the bank read " + stateName((int) top[0]) + " floor " + top[1] + ", wanted 69";
            testOldStepCeil = true;
            double[] mix = new Maker(p).node(b, line, 9.5, 0.5, 0);
            if (Math.abs(mix[1] - 68) > 1e-6 || mix[13] >= 69) return "cover (control): the mixed read gave floor " + mix[1] + " ceiling " + mix[13];
            return harmCheck();
        } finally { testOldCoverEscape = oc; testOldStepCeil = os; testOldOverhang = oo; }
    }

    /** Also: harm one block below the feet with no floor at them (lava under a ledge) is never read as footing. */
    static String harmCheck() {
        boolean old = testOldHarmEscape;
        Horse b = new Horse().withJump(1.2); b.half = 0.79; b.safeDrop = 5.5; b.body = 3.05; b.step = 1.2;
        Probe p = (x, y, z) -> y <= 63 ? code(SOLID, 1) : y == 64 && x >= 9 && x <= 11 && z >= -1 && z <= 1 ? code(HARM, 0) : code(AIR, 0);
        int n = 31; double[] lx = new double[n], ly = new double[n], lz = new double[n];
        for (int i = 0; i < n; i++) { lx[i] = 10 + i; ly[i] = 64; lz[i] = 0.5; }
        Route line = new Route(lx, ly, lz, new byte[n]);
        try {
            testOldHarmEscape = false;
            Plan pl = planBest(new Maker(p), line, b, routeAsk(true), 10.0, 64, 0.5, false, 0);
            if (pl.status != GO || !pl.harmEscaped || pl.expanded <= 1) return "harm: a Belgian in a berry bush didn't plan out (status " + pl.status + ", escaped " + pl.harmEscaped + ", nodes " + pl.expanded + ", " + pl.rule + ")";
            testOldHarmEscape = true;
            Plan pc = planBest(new Maker(p), line, b, routeAsk(true), 10.0, 64, 0.5, false, 0);
            if (pc.expanded > 1) return "harm (control): the 1.4.2 read planned out of the bush, nodes " + pc.expanded;
            testOldHarmEscape = false;
            Maker m = new Maker((x, y, z) -> y <= 62 ? code(SOLID, 1) : y == 63 && x >= 9 && x <= 11 ? code(HARM, 0) : y == 63 ? code(SOLID, 1) : code(AIR, 0));
            m.escapeHarm(10, 0.5, HARM_ESCAPE, 65);
            if (m.node(b, line, 10.0, 0.5, 0)[0] != HURTS) return "harm: lava two below the feet read as footing";
            return null;
        } finally { testOldHarmEscape = old; }
    }

    static String overhangCheck() {
        boolean old = testOldOverhang;
        Horse w = new Horse().withJump(0.7); w.body = 3.05;
        Horse b = new Horse().withJump(1.2); b.half = 0.8; b.safeDrop = 5.5; b.body = 3.05;
        // {jump, thick (rock on up to 90), underside over the floor, new floor (over 64; -1: a wall), old floor (-1: a wall)}
        double[][] rows = {
            {0.7, 0, 4, 0, -1}, {0.7, 1, 4, 0, -1}, {0.7, 1, 2, -1, -1},
            {1.2, 0, 4, 0, 5}, {1.2, 0, 6, 0, 7}, {1.2, 0, 8, 0, -1}, {1.2, 1, 5, 0, -1}, {1.2, 1, 8, 0, -1}, {1.2, 0, 2, 3, 3},
        };
        for (double[] rw : rows) {
            final int under = 64 + (int) rw[2]; final boolean thick = rw[1] > 0;
            Probe p = (x, y, z) -> y <= 63 || y == under || thick && y > under && y <= 90 ? code(SOLID, 1) : code(AIR, 0);
            Col c = column(p, rw[0] < 1 ? w : b, 0, 0, 64);
            double want = old ? rw[4] : rw[3];
            boolean wall = c.state == TOO_HIGH;
            boolean right = want < 0 ? wall : c.state == OK && Math.abs(c.floor - 64 - want) < 1e-6;
            if (!right) return "overhang: horse " + rw[0] + (thick ? " thick rock" : " a deck") + " " + (int) rw[2] + " over the floor read " + stateName(c.state)
                    + " floor +" + String.format("%.1f", c.floor - 64) + ", wanted " + (want < 0 ? "a wall" : "+" + want);
        }
        int n = 41;
        double[] lx = new double[n], ly = new double[n], lz = new double[n];
        for (int i = 0; i < n; i++) { lx[i] = i + 0.5; ly[i] = 64; lz[i] = 0.5; }
        Route line = new Route(lx, ly, lz, new byte[n]);
        Ask ask = new Ask(); ask.half = 3; ask.ahead = 35;
        // A deck 4 over the floor, and a rock tunnel 5 over it, across the line from 15 to 25: the Belgian rides under, no jump.
        Probe deck = (x, y, z) -> y <= 63 || y == 68 && x >= 15 && x <= 25 && Math.abs(z) <= 8 ? code(SOLID, 1) : code(AIR, 0);
        Probe tunnel = (x, y, z) -> y <= 63 || y >= 69 && y <= 90 && x >= 15 && x <= 25 && Math.abs(z) <= 8 ? code(SOLID, 1) : code(AIR, 0);
        for (int t = 0; t < 2; t++) {
            Plan pl = plan(new Maker(t == 0 ? deck : tunnel), line, b, ask, 0.5, 64, 0.5, false, 0);
            int jumps = 0; for (Point q : pl.pts) if (q.edge != E_WALK) jumps++;
            String what = t == 0 ? "a deck 4 over" : "a tunnel 5 over";
            if (!old && (pl.status != GO || jumps != 0)) return "overhang: " + what + ": plan " + pl.status + ", jumps " + jumps + ", " + pl.rule;
            if (old && pl.status == GO && jumps == 0) return "overhang (old rule): " + what + " ridden under";
        }
        // A pocket sealed in a cliff: the line runs into rock from 20 on; inside, a void 4 high with its floor 5 under the line's. The column reads
        // the pocket's floor, and the ceiling guard keeps the plan out of it (without the guard: a 5 drop through rock, inside a Belgian's 5.5).
        Probe cliff = (x, y, z) -> y <= 63 && x < 20 || x >= 20 && y <= 90 && !(x >= 20 && x <= 30 && Math.abs(z) <= 8 && y >= 59 && y <= 62) ? code(SOLID, 1) : code(AIR, 0);
        Col pc = column(cliff, b, 22, 0, 64);
        if (!old && !(pc.state == OK && pc.under && Math.abs(pc.floor - 59) < 1e-6)) return "overhang: the pocket's column read " + stateName(pc.state) + " floor " + pc.floor;
        Plan pp = plan(new Maker(cliff), line, b, ask, 0.5, 64, 0.5, false, 0);
        double deepest = 64; for (Point q : pp.pts) deepest = Math.min(deepest, q.floor);
        if (pp.status == GO || deepest < 63) return "overhang: a plan into a pocket sealed in rock, status " + pp.status + ", deepest " + String.format("%.1f", deepest - 64);
        return null;
    }
}
