package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Steers a ridden horse along a route: the rider's yaw (the horse follows it while moving: BhHorseSteering.riddenRotation falls
 * through to vanilla's) and the movement keys' result. Nothing else, so the packets are the ones a person riding would send, and
 * nothing here loads a chunk or asks the server for anything. Version 2: the route is a corridor, Trail (3 either side, locked)
 * or Wide (8, learns). Every few ticks Footing plans the next 20 to 24 blocks inside it against the blocks the client holds:
 * round trees, fences and passive mobs, over any step this horse's own jump clears, never off a drop that would hurt. The horse
 * jumps where the ground says, not where the recording did. Steering and the gait follow the horse's measured speed, so a fast
 * breed doesn't swing wide, and in water it leans against the current by how far it's being pushed off. The one thing it does
 * differently from a person: when the server goes quiet it lets go of forward. handleMoveVehicle refuses a move over 10 blocks
 * from where the tick began, and after a stall the queued moves arrive in one tick. A horse standing still queues nothing that
 * can be refused.
 */
public final class Replay {
    private Replay() {}

    /** When the server's own tick was last heard from: see fromServerTick. */
    public static volatile long lastPacketNanos = System.nanoTime();
    public static volatile boolean testAnyPacket;
    private static boolean holding;
    private static double hostileAt = 1e9;
    private static int planSide;

    /** From the netty thread, for every packet: one instanceof and one volatile write. */
    public static void packet(net.minecraft.network.protocol.Packet<?> p) {
        if (testAnyPacket || fromServerTick(p)) lastPacketNanos = System.nanoTime();
    }

    /**
     * Whether a packet says the server's tick is running. Mods' payloads don't: a mod's own thread goes on sending them through
     * a stall, which let go of the hold early, so the horse rode on and its moves were refused. Vanilla's packets come from the
     * tick, and so does NeoForge's time payload, which stands in for vanilla's.
     */
    public static boolean fromServerTick(net.minecraft.network.protocol.Packet<?> p) {
        if (p instanceof net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket c)
            return c.payload() instanceof net.neoforged.neoforge.network.payload.ClientboundCustomSetTimePayload;
        if (p instanceof net.minecraft.network.protocol.game.ClientboundBundlePacket b) {
            for (Object s : b.subPackets()) if (fromServerTick((net.minecraft.network.protocol.Packet<?>) s)) return true;
            return false;
        }
        return true;
    }

    /**
     * The quiet hold, for routes and auto-ride alike. The server is quiet to a horse that's moving when its tick hasn't been heard for
     * QUIET_NANOS: a moving horse's own position comes back every 3 ticks. It starts only on a moving horse, because a standing horse can
     * hear nothing for a second or more on a healthy server, and once started it lasts until the tick is heard again.
     */
    static boolean quiet(double speed) {
        boolean silent = System.nanoTime() - lastPacketNanos > QUIET_NANOS;
        holding = silent && (holding || speed > 0.05);
        return holding;
    }

    public static final double NEAR = 32;
    public static final String HOME_ID = "home";
    public static final double TRAIL_HALF = 3, WIDE_HALF = 8;
    public static double halfFor(boolean wide) { return Footing.testOldWidth ? (wide ? WIDE_HALF : TRAIL_HALF) : Footing.ONE_HALF; }
    private static final long QUIET_NANOS = 500_000_000L;
    private static final double OFF_LIMIT = 16;
    private static final int STUCK_TICKS = 80, LAND_WAIT_TICKS = 1200, MOB_WAIT_TICKS = 40, NO_WAY_TICKS = 20, CHARGE = 11, PLAN_EVERY = 4;   // CHARGE: 1.3.0 S4, 11 key ticks, the full jump off vanilla's 10-tick float edge (Footing.chargeScale)
    public static final int CHARGE_KEY_TICKS = CHARGE;
    private static final double JUMP_NEAR = 12;
    private static final float YAW_RATE = 14, YAW_RATE_AIR = 6;
    private static final double[] LAND_AHEAD = {8, 16};   // inside a view distance of 2 at any spot, so a wait can always end
    private static final double[] FRAC = {0, 0.2, 0.45, 0.7, 1.0};   // Icy's BhGears: each gear's share of the horse's own speed

    public static boolean testNoQuietHold;
    public static boolean testNoLean;
    public static boolean testOldMouse, testOldAir;
    public static int lastMouseLooks, lastAirTicks;
    private static final int LOOK_HOLD_TICKS = 60;
    private static final float LOOK_EASE = 3;
    private static int lookHold, mouseLooks, airTicks;
    private static boolean easing;
    private static Footing.Banks banks = new Footing.Banks();
    public static String lastEnd = "";
    /** What ended it, for "hostile", "in_the_way" and "blocked": what it was and how far. Never a position or a player's name. */
    public static String lastEndWhat = "";
    public static int lastJumpsObstacle, lastJumpsHop, lastDetours, lastPlans, lastNoWay, lastTicks, lastMobWaits, lastAttacks, lastOtherDamage, lastHostilesKeptClear;
    public static double lastPlanMsMax, lastWorstOff, lastHostileNearest;
    public static boolean lastLearnSent;
    private static Object[] endArgs;
    private static String endKey;

    private static boolean active, fullSpeed;
    private static boolean walkOnly, hitchAsked;
    /** 1.4.9: this ride's arrival option (Net.ARRIVALS; ArriveChoice.take at the start). Only "post" asks for hitching posts. */
    private static String arrive = Net.ARRIVE_POST;
    public static String arrival() { return arrive; }
    private static double[] goal;
    private static String name, routeId;
    private static ClientRoutes.Item item;
    private static List<HomePlan.Leg> legs;
    private static int legAt;
    private static double offLimit, worstOffArc, half;
    private static String worstOffWhat = "";
    private static boolean turningIn, flying, airborne, wide;
    private static double takeOffArc;
    // 1.3.0 landing: the jump's top and its take-off height, so "down at" says how far it fell.
    private static double takeOffY, apexY, groundY;
    public static boolean testOldRetrigger;
    private static boolean reverse;
    private static Follower follower;
    private static AbstractHorse horse;
    private static Footing.Horse fh;
    private static Footing.Maker maker;
    private static ClientProbe probe;
    private static Footing.Plan plan;
    private static float yaw, lastYaw;
    private static boolean forward, charging, armed;
    private static int chargeLeft, chargeHeld;
    // 1.2.5 J1/J2: easing off for a face that showed late; late faces met and jumps lost this ride; the tick of the last release (-1
    // none).
    private static boolean jumpEasing;
    private static int lateJumps, jumpsLost, releasedAt = -1;
    /**
     * 1.3.0 S4: a riding jump's scale comes from the ticks the key is held (Footing.chargeScale): 9 ticks give 0.756, 10 is full
     * only on a float edge, 11 and 12 are full. 1.2.5's "let go early at the face" released at 9 ticks, so a standing horse at a
     * face always jumped at 0.756.
     */
    public static boolean testOldEarlyRelease;
    private static int delayedHops, delayedAt = -1;
    private static boolean delayedRelease;
    public static int lastDelayedHops;
    /** Ticks after a release on the ground with no take-off before the jump counts as lost. */
    static final int TAKE_OFF_TICKS = 8;
    public static boolean testOldLateJump;
    public static int lastJumpsLost, lastLateJumps;
    private static double prevX, prevY, prevZ, anchorX, anchorY, anchorZ, moved, worstOff, startArc;
    private static double speed, topEst, drift;
    private static int mobSince;
    private static int anchorTick, ticks, waitLand, waitMob, hurtPlayer, hurtHorse, noWay, planAt, lastDetourAt;
    private static int quietTicks, quietHolds, landWaits, snapBacks, jumpsDone, jumpsObstacle, jumpsHop, slowed, otherDamage, mobWaits, plans, detours, noWays, attacks;
    private static final MobCircles.Seen seen = new MobCircles.Seen();
    private static double planMsMax;
    /**
     * A wall-clock maximum catches a GC pause or a render stall that lands mid-plan; CPU time is what the search itself cost.
     * The ride's p95 and max go in the end line. On Windows the thread CPU clock moves in 15.6 ms steps, so the wall-clock p95
     * rides along: a stall lands on a few plans, not on 5% of them, so the p95 of the wall clock is the number to judge by; CPU
     * p95 is the coarse cross-check.
     */
    private static final java.lang.management.ThreadMXBean CPU = java.lang.management.ManagementFactory.getThreadMXBean();
    private static final boolean CPU_ON = CPU.isCurrentThreadCpuTimeSupported();
    private static float[] planCpuMs = new float[256], planWallMs = new float[256];
    private static int planCpuN;
    public static double lastPlanCpuP95 = -1, lastPlanCpuMax = -1, lastPlanWallP95 = -1;
    private static long cpuNanos() { return CPU_ON ? CPU.getCurrentThreadCpuTime() : 0; }
    private static void planCpu(long c0, double wallMs) {
        if (planCpuN == planCpuMs.length) { planCpuMs = java.util.Arrays.copyOf(planCpuMs, planCpuN * 2); planWallMs = java.util.Arrays.copyOf(planWallMs, planCpuN * 2); }
        planCpuMs[planCpuN] = CPU_ON ? (float) ((CPU.getCurrentThreadCpuTime() - c0) / 1e6) : -1;
        planWallMs[planCpuN++] = (float) wallMs;
    }
    private static double p95(float[] src) {
        float[] a = java.util.Arrays.copyOf(src, planCpuN);
        java.util.Arrays.sort(a);
        return a[Math.max(0, (int) Math.ceil(planCpuN * 0.95) - 1)];
    }
    /** {CPU p95, CPU max, wall p95} of this ride's plans in ms; -1 when there were none. */
    private static double[] planCpuStats() {
        if (planCpuN == 0) return new double[] {-1, -1, -1};
        double mx = -1; for (int i = 0; i < planCpuN; i++) mx = Math.max(mx, planCpuMs[i]);
        return new double[] {p95(planCpuMs), mx, p95(planWallMs)};
    }
    private static int nodesMax;
    private static boolean wasQuiet, freeLook;
    private static int origGear, wantGear, gear, gearChangedAt;
    // The line the horse actually rode, for a Wide route to learn from.
    private static double[] rx = new double[512], ry = new double[512], rz = new double[512];
    private static byte[] rf = new byte[512];
    private static int rn;
    private static int rideFlags;

    /** 1A: WASD or jump pauses the ride; 2 s after the last key it carries on from where the horse is, within NEAR of the line. */
    public static final int RESUME_TICKS = 40;
    /** 1B: step out when nothing gets through, up to this many tries before it stops and names what's in the way. */
    public static final int STEP_TRIES = 3;
    private static final double[] STEP_HALF_ADD = {6, 12}, STEP_AHEAD_ADD = {0, 16};
    private static final double OPEN_HALF = 24, OPEN_AHEAD = 48, STEP_PROGRESS = 16;
    public static boolean testOldResume, testOldStepOut, testOldDetour;
    public static boolean testOldStuckAnchor;
    /**
     * Each round the face showed late, Replay eased off for a run-up (forward let go), then charged standing; the horse left the
     * ground at once, the delayed release was held for cover (1.3.3), and round again: 140 rounds, 1073 ticks in the air, before
     * it got onto the face. The stuck anchor reset on every tick it wasn't pressing forward, and the easing is one, so the
     * 4-jumps-without-moving rule never counted past 1.
     */
    public static boolean testOldEaseAnchor;
    public static boolean testOldEndExecute;
    /**
     * {obstacle, hop} x {count, sum of measured/model, min, max}, every ride since the client started. Counted only for a
     * take-off that flew 1 block or more.
     */
    public static final double[][] FLIGHT = {{0, 0, 9, 0}, {0, 0, 9, 0}};
    private static double trigSpeed, takeOffX, takeOffZ;
    private static boolean trigHop;
    private static int lateHops;
    public static int lastLateHops;
    /**
     * 1.3.8 SP: vanilla keeps a release pending until the horse is on the ground (PendingJump), so a hop whose release came in
     * the air and landed in the lake kept scale 1.00 through 87 s of swimming; the next ground tick fired it (top 7.2, fell 6.2)
     * as Replay began a new charge.
     */
    public static boolean testOldStalePending;
    private static int pendingOkUntil = -1, staleReleases;
    private static float lastPending;
    public static int lastStaleReleases;
    public static boolean testOldLateHop;
    static final double LATE_HOP_BELOW = 0.3;
    private static int lateHopsHeld;
    public static int lastLateHopsHeld;
    /**
     * 1.3.8 ER: a gap hop's charge was sized at the trigger's speed and let go by count; a horse speeding up (to a canter for
     * the jump) ran 6.1 in an 8-tick charge where 1.4 was allowed and left past the edge.
     */
    public static boolean testOldEdgeRelease;
    private static double hopTx, hopTz, hopDx, hopDz, hopTarget;
    private static int edgeReleases;
    public static int lastEdgeReleases;
    private static double swimBlocks, swimBlocksLongest;
    public static double lastSwimBlocksLongest;
    public static int lastBankArms, lastBankExpiries, lastBankDryStalls;
    public static final int STUCK_JUMPS = 4;
    private static int anchorJumps;
    /** This ride: stuck-spot firings, and the jumps fired without moving a block when the first one fired (-1: none yet). */
    public static int stuckFires, firstStuckJumps = -1;
    public static boolean testOldCover;
    private static Edit.Meta rideMeta;
    private static double[][] rideArcs, rideStops;
    private static final java.util.List<Edit.Stretch> rideOrder = new java.util.ArrayList<>();
    private static int stopIdx, stopHeld, lastStretch = -1;
    private static boolean stopping;
    public static int stopsMade, stopHeldMax, lastStopsMade, lastStopHeldMax;

    /** The route's line when this ride began: the leg in hand is ridden on it. */
    private static byte[] rideData;
    public static int legSwitches, lastLegSwitches;

    /**
     * A leg ends at a stop. If the route was edited while it was ridden, the rest of the ride picks up the new line here, from
     * where the horse stands; with no stop, the old line is ridden to the end.
     */
    private static void legDone() {
        ClientRoutes.Item it = routeId == null ? null : ClientRoutes.byId(routeId);
        if (it == null || it.route == null || rideData == null || java.util.Arrays.equals(it.data, rideData)) return;
        double[] near = Follower.nearest(it.route, horse.getX(), horse.getY(), horse.getZ());
        follower = new Follower(it.route, reverse, near[0]);
        rideData = it.data; item = it; plan = null; legSwitches++;
        rideMeta = ClientRoutes.metaOf(routeId);
        rideOrder.clear(); rideArcs = null; rideStops = null; lastStretch = -1; stopIdx = 0;
        if (rideMeta != null && !rideMeta.stretches.isEmpty()) {
            rideArcs = Edit.arcsOn(rideMeta, follower.route, reverse, rideOrder);
            rideStops = Edit.stopArcs(rideMeta, follower.route);
            while (stopIdx < rideStops.length && rideStops[stopIdx][0] <= follower.arc + 1) stopIdx++;   // the stops already behind
        }
        Routes.LOG.info("[forgeward_routes] leg done: the route was edited during it, so the ride goes on on the new line from {} along of {}", Math.round(follower.arc), Math.round(follower.route.length));
    }

    public static final double TRAIL_BEND_HALF = 1.5;
    public static boolean testOldTrailBend;
    public static int trailBendPlans, lastTrailBendPlans;

    /** The sharpest turn of the line over the next "ahead" blocks, in 4-block windows (degrees). */
    static double bendAhead(Route r, double arc, double ahead) {
        double worst = 0;
        for (double a = arc; a <= Math.min(r.length - 8, arc + ahead); a += 2) {
            double[] p = r.at(a), q = r.at(a + 4), t = r.at(a + 8);
            worst = Math.max(worst, Math.abs(Mth.wrapDegrees((float) (Mth.atan2(t[2] - q[2], t[0] - q[0]) - Mth.atan2(q[2] - p[2], q[0] - p[0])) * Mth.RAD_TO_DEG)));
        }
        return worst;
    }

    /** The ride's corridors in words: "Wide"/"Trail" for one kind, else how many stretches of each (the replay end line). */
    static String corridorWords() {
        if (rideOrder.isEmpty()) return wide ? "Wide" : "Trail";
        int w = 0, t = 0; for (Edit.Stretch st : rideOrder) { if (Net.TRAIL.equals(st.corridor)) t++; else w++; }
        return t == 0 ? "Wide" : w == 0 ? "Trail" : "stretches " + w + " Wide and " + t + " Trail" + (trailBendPlans > 0 ? " (" + trailBendPlans + " Trail plans narrowed at a bend)" : "");
    }

    static String corridorAt(double arc) {
        if (rideArcs == null || rideOrder.isEmpty()) return Net.WIDE;
        int i = Edit.stretchAt(rideArcs, arc);
        return i < 0 ? Net.WIDE : rideOrder.get(i).corridor;
    }

    static String gaitAt(double arc) {
        if (rideArcs == null || rideOrder.isEmpty()) return Edit.NORMAL;
        int i = Edit.stretchAt(rideArcs, arc);
        return i < 0 ? Edit.NORMAL : rideOrder.get(i).gait;
    }

    /** At a stop: hold still for its wait (counted once the horse stands), then ride on. True while held. */
    private static boolean atStop(Follower f) {
        if (rideStops == null || stopIdx >= rideStops.length) return false;
        double[] st = rideStops[stopIdx];
        if (f.arc < st[0] - 0.75) return false;
        if (!stopping) { stopping = true; stopHeld = 0; Routes.LOG.info("[forgeward_routes] stop: at {} along, waiting {} ticks", Math.round(f.arc), (int) st[1]); }
        if (horse.getDeltaMovement().horizontalDistance() < 0.02) stopHeld++;
        if (stopHeld >= st[1]) {
            stopsMade++; stopHeldMax = Math.max(stopHeldMax, stopHeld);
            Routes.LOG.info("[forgeward_routes] stop: waited {} ticks at {} along, riding on", stopHeld, Math.round(f.arc));
            stopIdx++; stopping = false;
            legDone();
            return false;
        }
        return true;
    }
    public static boolean testOldLandTrigger;
    public static int takeOffs, landings;
    public static boolean testOldFullCharge;
    public static int jumpsSized, lastKeys;
    /** How far a sized jump tops the rise. */
    static final double APEX_MARGIN = 1.0;
    /** The last jump's planned top over its take-off (Footing.jumpHeight of the power used), for its landing line. */
    private static double plannedTop;

    /**
     * 1.3.0 S5: the fewest key ticks (1..9; 10 is full only on a float edge) whose jump power, by vanilla's scale, tops the rise
     * by APEX_MARGIN and has a take-off point for it at this speed.
     */
    static int chargeFor(Footing.Horse h, Footing.Point jp, double gap, double speed) {
        if (RoutesClient.TEST && testOldFullCharge) return CHARGE;
        if (jp.edge == Footing.E_HOP) return RoutesClient.TEST && testOldHopCharge ? CHARGE : Footing.hopCharge(h, jp.rise, gap, speed, CHARGE);
        for (int k = 1; k <= 9; k++) {
            double p = h.jumpPower * Footing.chargeScale(k);
            if (Footing.jumpHeight(p) >= jp.rise + APEX_MARGIN && !Double.isNaN(Footing.takeOff(h, p, jp.rise, speed)[0])) return k;
        }
        return CHARGE;
    }
    /**
     * Now the fewest key ticks (1..9, else CHARGE) whose flight (Footing.flight at this speed, vanilla's forward push 0.4 x the
     * scale) is still above the landing's rise when the whole horse has crossed the gap (gap + its length + the take-off
     * margin), and whose fall from its top to the landing stays within the horse's safe drop.
     */
    public static boolean testOldHopCharge;
    private static int fallsPast6, earlyLeaves; private static double hopSpeedMax, topErrMax;
    public static int lastFallsPast6, lastEarlyLeaves; public static double lastHopSpeedMax, lastTopErrMax;

    static final double HOP_TARGET = Footing.HOP_TARGET;
    public static boolean testOldHopTarget;

    /**
     * 1.3.3 DH: a standing jump at a +2.5 face left the ground 0.0 into its charge, so its release came in the air; vanilla kept
     * it pending and fired it on landing as a hop no Cover check saw (1.3.0 S3 counted it a "delayed hop"), onto a slab under
     * the face's lip, where the search had no room to start from.
     */
    public static boolean testOldDelayedHop;
    private static double lastJumpRise;
    private static int delayedHeld;
    public static int lastDelayedHeld;

    /** The rows whose question is learning leave it off. */
    public static boolean testNoLearn;
    /** 1.3.4: column reads this ride that chose a floor under an overhang (Footing.OVERHANG_PICKS, counted from the ride's start). */
    private static long overhangAt;
    public static long lastOverhangPicks;

    /** True when the horse's pending riding jump must not fire here (Cover or no room where it stands); says so once and closes the delayed release. */
    public static boolean holdPending(net.minecraft.world.entity.animal.horse.AbstractHorse h) {
        if (!active || h != horse || !(delayedRelease || delayedAt >= 0) || !h.onGround() || RoutesClient.TEST && testOldDelayedHop) return false;
        Minecraft mc = Minecraft.getInstance();
        String why = coverAbove(mc, 1.0, lastJumpRise, h.getY());
        if (why != null) why = "cover: " + why;
        else if (maker != null && fh != null && follower != null) {
            int st = (int) maker.node(fh, follower.route, h.getX(), h.getZ(), follower.arc)[0];
            if (st != Footing.OK && st != Footing.OK_WATER) why = "room: where it stands reads " + Footing.stateName(st);
        }
        if (why == null) return false;
        // 1.3.6: what the planner reads where it stands (its cell, floor and ceiling over the hooves), so a plan that put a jump here shows why.
        if (maker != null && fh != null && follower != null) {
            double[] n = maker.node(fh, follower.route, h.getX(), h.getZ(), follower.arc);
            why += String.format("; the planner reads where it stands: %s, floor %+.2f, ceiling %s", Footing.stateName((int) n[0]), n[1] - h.getY(),
                    n.length > 13 && n[13] < Footing.NO_TREE ? String.format("%+.2f", n[13] - h.getY()) : "none read");
        }
        delayedHeld++;
        delayedRelease = false; delayedAt = -1;
        Routes.LOG.info("[forgeward_routes] jump: delayed release held ({}), at {} along; the plan triggers its own jump if there is one", why, String.format("%.1f", follower == null ? 0 : follower.arc));
        return true;
    }

    /**
     * Rig only: mark the columns under the horse's own footprint as stuck marks, as a swimming horse drifts onto marks made a
     * row ahead of it; how many were marked.
     */
    public static int testMarkUnderHorse() {
        if (!RoutesClient.TEST || !active || horse == null || maker == null || fh == null) return 0;
        int n = 0;
        for (int x = Mth.floor(horse.getX() - fh.half + 0.02); x <= Mth.floor(horse.getX() + fh.half - 0.02); x++)
            for (int z = Mth.floor(horse.getZ() - fh.half + 0.02); z <= Mth.floor(horse.getZ() + fh.half - 0.02); z++) { maker.nogo(x, z); n++; }
        plan = null;
        return n;
    }

    /** Rig only: as if a jump of this rise had left the ground before its release and just landed with it pending. */
    public static void testArmDelayed(double rise) { if (!RoutesClient.TEST || !active) return; delayedRelease = false; delayedAt = ticks; pendingOkUntil = ticks + TAKE_OFF_TICKS + 2; lastJumpRise = rise; }

    /**
     * Rig only: as if a hop's release had come in the air and the horse had just landed in water with it pending: vanilla's
     * pending jump set to this scale, Replay's delayed release open.
     */
    public static void testLandInWaterPending(float scale) {
        if (!RoutesClient.TEST || !active || horse == null) return;
        if (horse instanceof PendingJump p) p.forgeward_routes$setPending(scale);
        // A hop in the air with its release given (pending), about to come down: the landing code below runs on the next tick, in the water.
        lastPending = scale; delayedRelease = true; flying = true; airborne = true; pendingOkUntil = Integer.MAX_VALUE;
        takeOffArc = follower == null ? 0 : follower.arc; takeOffX = horse.getX(); takeOffZ = horse.getZ(); takeOffY = groundY = apexY = horse.getY();
        lastKeys = CHARGE; plannedTop = 0; trigHop = true; trigSpeed = speed; jumpsDone++; jumpsHop++;
        Routes.LOG.info("[forgeward_routes] jump: a hop's release pending at {}, the horse in the water", String.format("%.2f", scale));
    }

    /** 1.3.8 BK: water within WATER_AHEAD blocks ahead of the horse (its heading), 2 either side, from 2 under its feet to 1 over: a bank. */
    static final int WATER_AHEAD = 5;
    static boolean waterAhead(Minecraft mc, AbstractHorse h) {
        if (mc.level == null || h == null) return false;
        double yr = Math.toRadians(h.getYRot()), fx = -Math.sin(yr), fz = Math.cos(yr);
        int fy = Mth.floor(h.getY());
        net.minecraft.core.BlockPos.MutableBlockPos p = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int a = 1; a <= WATER_AHEAD; a++)
            for (int s = -2; s <= 2; s++) {
                int bx = Mth.floor(h.getX() + fx * (a + fh.half) - fz * s), bz = Mth.floor(h.getZ() + fz * (a + fh.half) + fx * s);
                for (int dy = -2; dy <= 1; dy++)
                    if (mc.level.getFluidState(p.set(bx, fy + dy, bz)).is(net.minecraft.tags.FluidTags.WATER)) return true;
            }
        return false;
    }

    /** Rig only: vanilla's pending jump on the ridden horse now. */
    public static float testPendingNow() { return horse == null ? 0 : PendingJump.of(horse); }

    public static int coverHolds;
    private static boolean coverHeld;
    private static String coverWhat;

    private static String coverAbove(Minecraft mc, double front, double rise) { return coverAbove(mc, front, rise, groundY); }

    /** As coverAbove, from this ground height (1.3.3 DH: where a pending release would fire, not the last take-off's ground). */
    private static String coverAbove(Minecraft mc, double front, double rise, double gY) {
        if (mc.level == null || mc.player == null || horse == null) return null;
        double head = mc.player.getEyeY() - horse.getY() + 0.25;
        double y0 = gY + head, y1 = y0 + Math.max(0, rise) + 0.6;
        float yr = horse.getYRot() * Mth.DEG_TO_RAD;
        double fx = -Mth.sin(yr), fz = Mth.cos(yr), to = Math.max(0, front) + horse.getBbWidth() / 2 - 0.3;
        net.minecraft.core.BlockPos.MutableBlockPos pos = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (double a = 0; a <= to + 0.01; a += 0.5) for (double s = -0.3; s <= 0.31; s += 0.3) {
            int bx = Mth.floor(horse.getX() + fx * a - fz * s), bz = Mth.floor(horse.getZ() + fz * a + fx * s);
            for (int by = Mth.floor(y0); by <= Mth.floor(y1); by++) {
                pos.set(bx, by, bz);
                net.minecraft.world.level.block.state.BlockState st = mc.level.getBlockState(pos);
                if (st.isSuffocating(mc.level, pos))
                    return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()) + " " + String.format("%.1f", by - gY) + " over the hooves";
            }
        }
        return null;
    }
    public static boolean testOldSwimEnd;
    public static int lastSwimOuts, lastSwimLongest;
    public static int lastStartEscapes;
    /** 1.3.5: start-cell escapes past a narrow solid, and out from under cover, the last ride. */
    public static int lastThinEscapes, lastCoverEscapes;
    private static int startEscapes;
    private static boolean escaping;
    /** 1.3.5: plans this ride made out past a narrow solid where the horse stood. */
    /** 1.3.5 (ride back out): where the last no-way ride was refused (x, z), for RideTo's keep-out circle; null when none. */
    static double[] lastRefusedAt;
    private static int thinEscapes;
    private static boolean thinEscaping;
    /** 1.3.5: plans this ride made out from under cover lower than horse and rider. */
    private static int coverEscapes;
    private static boolean coverEscaping;
    /** 1.4.3: plans that walked out of something that hurts where the horse stood (Footing.HARM_ESCAPE), this ride. */
    private static int harmEscapes;
    private static boolean harmEscaping;
    public static int lastHarmEscapes;
    private static final int SWIM_OUT_TICKS = 600;
    private static final double SWIM_OUT_HALF = 28;
    private static int swimOuts, swimTicks, swimLongest, swimLoggedAt = -1;
    public static int lastPauses, lastResumes, lastStepOuts, lastStepTries, lastStuckMarks;
    public static String lastDetour = "";
    private static boolean paused;
    private static int pauseKeyAt, pauseStill, pauses, resumes, stepTries, stepOuts, stuckMarks, marksLifted;
    /** 1.3.6: last ride's stuck marks lifted from under the horse. */
    public static int lastMarksLifted;
    private static double pauseLeaveArc, preSpeed, stepFromArc = -1, stepHalf, stepAhead, stepUntilArc = -1;
    private static int pauseStart, detourStill, pauseMoving;
    private static boolean detourHit;
    private static Route forwardRoute;
    private static double[] dx_ = new double[256], dy_ = new double[256], dz_ = new double[256];
    private static int dn;

    public static boolean paused() { return active && paused; }
    static int rideSeq() { return rideSeq; }
    public static boolean active() { return active; }
    public static String routeId() { return routeId; }
    public static boolean reversed() { return reverse; }
    public static boolean goingHome() { return active && HOME_ID.equals(routeId); }
    public static String legName() { return name; }
    public static double arc() { return active ? follower.arc : 0; }
    public static double off() { return active ? follower.off : 0; }
    public static double left() { return active ? follower.route.length - follower.arc : 0; }
    public static int jumpsDone() { return jumpsDone; }
    public static int quietHolds() { return quietHolds; }
    public static int gear() { return gear; }
    public static boolean holding() { return active && !forward; }
    public static boolean fullSpeed() { return fullSpeed; }
    public static double corridor() { return half; }

    /** Alt+G by default: gallop wherever the ground allows, whatever the recording's pace. It stays on until pressed again. */
    static void toggleFullSpeed() {
        fullSpeed = !fullSpeed;
        RoutesClient.say(Component.translatable(Routes.MOD_ID + (fullSpeed ? ".replay.full_on" : ".replay.full_off")));
        Routes.LOG.info("[forgeward_routes] full speed {}{}", fullSpeed ? "on" : "off", active ? " during a ride" : "");
    }

    /** On the rider's horse, near the route. The caller has checked the dimension. */
    public static boolean start(Minecraft mc, String id, String routeName, Route forwardRoute, boolean toStart) {
        boolean keepHere = stopHere; stopHere = false;   // 1.4.14: for this start only
        LocalPlayer p = mc.player;
        if (p == null || !(p.getControlledVehicle() instanceof AbstractHorse h) || !h.isSaddled() || h.getControllingPassenger() != p) {
            RoutesClient.say(Component.translatable(Routes.MOD_ID + ".list.ride_first"));
            return false;
        }
        double[] near = Follower.nearest(forwardRoute, h.getX(), h.getY(), h.getZ());
        if (near[1] > NEAR) {
            RoutesClient.say(Component.translatable(Routes.MOD_ID + ".key.too_far", routeName, Math.round(near[1])));
            Routes.LOG.info("[forgeward_routes] replay refused: \"{}\" is {} blocks away", routeName, Math.round(near[1]));
            return false;
        }
        if (active) end("user", false);
        cut = false; cutPart = false;
        // Only one drives: starting a route turns auto-ride off.
        AutoRide.end("route", true);

        follower = new Follower(forwardRoute, toStart, near[0]);
        lastEnd = ""; lastEndWhat = ""; endArgs = null; endKey = null; lastRefusedAt = null;
        turningIn = true;
        worstOffArc = 0; worstOffWhat = "";
        routeId = id;
        arrive = ArriveChoice.take(id);
        walkOnly = HitchArrive.HITCH_ID.equals(id);
        hitchAsked = false;
        item = HOME_ID.equals(id) ? null : ClientRoutes.byId(id);
        wide = item != null && item.wide();
        rideMeta = HOME_ID.equals(id) ? null : ClientRoutes.metaOf(id);
        rideOrder.clear(); rideArcs = null; rideStops = null; lastStretch = -1; marksSent = 0; rideData = item == null ? null : item.data; stopIdx = 0; stopHeld = 0; stopping = false; stopsMade = 0; stopHeldMax = 0; legSwitches = 0; trailBendPlans = 0;
        if (rideMeta != null && !rideMeta.stretches.isEmpty()) { rideArcs = Edit.arcsOn(rideMeta, follower.route, toStart, rideOrder); rideStops = Edit.stopArcs(rideMeta, follower.route); }
        // 1.4.14: a ride joined part way, or a cut line that starts at the horse, held at the stops behind it (they project onto its
        // start). Only the stops ahead and on this line count.
        if (rideStops != null) {
            double[] o = new double[2];
            java.util.List<double[]> ahead = new java.util.ArrayList<>();
            for (Edit.Stop st : rideMeta.stops) {
                follower.route.project(st.at[0], st.at[1], st.at[2], 0, follower.route.length, o);
                if (o[1] <= STOP_ON_LINE && (o[0] > follower.arc + 1 || keepHere && o[0] >= follower.arc - 2)) ahead.add(new double[] {o[0], st.waitTicks});
            }
            ahead.sort((x, y) -> Double.compare(x[0], y[0]));
            if (ahead.size() != rideStops.length) Routes.LOG.info("[forgeward_routes] stops: {} of {} ahead on this ride's line", ahead.size(), rideStops.length);
            rideStops = ahead.toArray(new double[0][]);
        }
        half = halfFor(wide);
        legs = null;
        legAt = 0;
        name = routeName;
        offLimit = Math.max(OFF_LIMIT, near[1] + 4);
        reverse = toStart;
        horse = h;
        fh = ClientProbe.horse(h);
        probe = new ClientProbe(mc.level);
        maker = new Footing.Maker(probe);
        if (walkOnly) { double[] e = forwardRoute.at(forwardRoute.length); goal = new double[] {e[0], e[2], Footing.GOAL_THIN}; } else goal = null;
        if (goal != null) maker.goalThin(goal[0], goal[1], goal[2]);
        maker.areas = ClientRoutes.areasFor(id, mc.level.dimension().location().toString());
        if (!maker.areas.isEmpty()) Routes.LOG.info("[forgeward_routes] no-go areas on this ride: {}", maker.areas.list.size());
        plan = null;
        yaw = lastYaw = p.getYRot();
        forward = true; charging = false; armed = false; chargeLeft = 0; chargeHeld = 0; jumpEasing = false; lateJumps = 0; jumpsLost = 0; releasedAt = -1; delayedHops = 0; delayedAt = -1; delayedRelease = false;
        rideSeq++; job = null; appliedPlans = 0; staleDropped = 0; mainN = 0; copyMsMax = 0; sectionsSum = 0; worstWall = -1; worstParts = "none";   // 1.3.0: a plan still out for the last ride is dropped
        prevX = anchorX = h.getX(); prevY = anchorY = h.getY(); prevZ = anchorZ = h.getZ();
        moved = 0; worstOff = 0; startArc = follower.arc;
        speed = 0.2; topEst = 0.43; drift = 0;
        anchorTick = ticks = waitLand = waitMob = noWay = anchorJumps = stuckFires = coverHolds = takeOffs = landings = jumpsSized = 0; lastKeys = -1; firstStuckJumps = -1; coverHeld = false; planAt = -100; lastDetourAt = -1000;
        hurtPlayer = p.hurtTime; hurtHorse = h.hurtTime;
        startEscapes = 0; escaping = false; thinEscapes = 0; thinEscaping = false; coverEscapes = 0; coverEscaping = false; harmEscapes = 0; harmEscaping = false;
        fallsPast6 = earlyLeaves = 0; hopSpeedMax = 0; topErrMax = 0; delayedHeld = 0; overhangAt = Footing.OVERHANG_PICKS.get();
        planSide = quietTicks = quietHolds = landWaits = snapBacks = jumpsDone = jumpsObstacle = jumpsHop = slowed = otherDamage = mobWaits = plans = detours = noWays = attacks = 0;
        seen.clear();
        planMsMax = 0; nodesMax = 0; planCpuN = 0;
        wasQuiet = false; freeLook = false; flying = false; airborne = false;
        lookHold = mouseLooks = airTicks = 0; easing = false;
        banks = new Footing.Banks();
        rn = 0; rideFlags = 0;
        capture(h, 0);
        Replay.forwardRoute = forwardRoute;
        pendingOkUntil = -1; staleReleases = 0; lastPending = 0; lateHopsHeld = 0; edgeReleases = 0; hopTarget = -1; swimBlocks = swimBlocksLongest = 0;
        paused = false; pauses = resumes = stepTries = stepOuts = stuckMarks = marksLifted = lateHops = 0; stepFromArc = -1; stepUntilArc = -1; lastDetour = "";
        swimOuts = swimTicks = swimLongest = 0; swimLoggedAt = -1;

        gear = origGear = Gait.current(h);
        wantGear = origGear > 0 ? origGear : Follower.CANTER;   // no gait set: canter
        gearChangedAt = -100;
        Gait.clearCruise();
        lastPacketNanos = System.nanoTime();
        active = true;
        Routes.LOG.info("[forgeward_routes] replay start: \"{}\" {}, {} blocks, joined {} blocks along, {} off the line, gait {}{}, {} corridor {} either side, horse clears {} (step {}, safe drop {}), recorded jumps {} (hints only)",
                name, toStart ? "to start" : "to end", Math.round(follower.route.length), Math.round(follower.arc), Math.round(near[1]), wantGear, fullSpeed ? ", full speed" : "",
                wide ? "Wide" : "Trail", half, String.format("%.1f", fh.clear), String.format("%.1f", fh.step), String.format("%.1f", fh.safeDrop), follower.jumpsPlanned());
        return true;
    }

    /** 1.4.14: a stop further than this from the ride's line isn't on it (a cut line meets its stops where its legs join). */
    static final double STOP_ON_LINE = 8;
    /** 1.4.14: the next ride starts at a stop the horse was taken to after a blocked cut: that stop still holds it for its wait. */
    static boolean stopHere;

    /** 1.4.12 free cuts: this ride is a cut of its route (FreeCut), not the saved line. A dead end hands it to RideTo's back-out. */
    private static boolean cut;
    /** 1.4.13: the cut started part way along the route (not at its end), so it isn't learned. */
    private static boolean cutPart;
    public static boolean onCut() { return active && cut; }

    /** 1.4.12: ride a free cut of a saved Wide route: the route's own ride (its arrival option and learning) on the cut's line. */
    static boolean startCut(Minecraft mc, String id, String routeName, Route forwardCut, boolean toStart, boolean fromPart) {
        if (!start(mc, id, routeName, forwardCut, toStart)) return false;
        cut = true; cutPart = fromPart;
        Routes.LOG.info("[forgeward_routes] replay: \"{}\" rides a free cut, {} blocks", routeName, Math.round(forwardCut.length));
        return true;
    }

    /** The stitched way home: the same follower on one line, naming each route as it joins it. Home rides the Trail corridor. */
    static boolean startHome(Minecraft mc, HomePlan plan) {
        String first = plan.legs.get(0).name();
        if (!start(mc, HOME_ID, first, plan.line, false)) return false;
        legs = plan.legs;
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".home.joining", first));
        return true;
    }

    /** Every client tick, before the horse and the rider move. */
    static void pre(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (p == null) { end("left", false); return; }
        Entity v = p.getControlledVehicle();
        if (v != horse || !horse.isAlive()) { end("dismounted", false); return; }
        ticks++;

        // Any steering takes over at once. Keys held from before the start don't count until they've been let go.
        boolean keys = mc.options.keyUp.isDown() || mc.options.keyDown.isDown() || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown() || mc.options.keyJump.isDown();
        if (paused) { pausedTick(mc, p, keys); return; }
        if (keys && armed) {
            if (RoutesClient.TEST && testOldResume) { end("steered", true); return; }
            pause(p);
            return;
        }
        if (!keys) armed = true;
        freeLook = RoutesClient.ICY && Gait.freeLookHeld();
        // The mouse never ends a ride, in any camera: only WASD or jump takes over. It moves the rider's view, and the horse keeps its
        // own heading (HorseSteerMixin). Left alone for 3 s, the view eases back to the heading, as SsLink does for Shoulder
        // Surfing.
        float looked = Mth.wrapDegrees(p.getYRot() - lastYaw);
        if (RoutesClient.TEST && testOldMouse) { if (!freeLook && Math.abs(looked) > 1) { end("steered", true); return; } }
        else if (Math.abs(looked) > 0.05F) { lookHold = LOOK_HOLD_TICKS; mouseLooks++; }

        boolean riderHit = p.hurtTime > hurtPlayer, horseHit = horse.hurtTime > hurtHorse;
        hurtPlayer = p.hurtTime; hurtHorse = horse.hurtTime;
        // Push-through: attacked, it rides on and plans clear of hostiles at once. A thorn bush, a fall or the cold rides on too. Only
        // riding.stop_when_hurt_by_anything stops it, for any hurt.
        if (riderHit || horseHit) {
            boolean attack = (riderHit && attacked(p, "rider")) | (horseHit && attacked(horse, "horse"));
            if (attack) { attacks++; plan = null; }
            if (RoutesClient.STOP_ANY_HURT.get()) { end("hurt", false); return; }
        }

        double x = horse.getX(), y = horse.getY(), z = horse.getZ();
        double step = Math.hypot(x - prevX, z - prevZ);
        boolean snapped = step > 3;
        if (snapped) snapBacks++;
        else { moved += step; speed = speed * 0.7 + Math.max(step, 0.02) * 0.3; }
        prevX = x; prevY = y; prevZ = z;
        boolean ground = horse.onGround(), water = horse.isInWater();

        Follower f = follower;
        f.step(x, y, z, speed, snapped);
        if (walkOnly) f.arrived = atSpot(x, z);
        if (f.off > worstOff) { worstOff = f.off; worstOffArc = f.arc; worstOffWhat = doing(f); }
        if (snapped) { turningIn = true; plan = null; }
        if (legs != null && legAt + 1 < legs.size() && f.arc >= legs.get(legAt + 1).arc()) {
            name = legs.get(++legAt).name();
            RoutesClient.say(Component.translatable(Routes.MOD_ID + ".home.joining", name));
            Routes.LOG.info("[forgeward_routes] home: leg {} of {}, \"{}\", {} blocks along", legAt + 1, legs.size(), name, Math.round(f.arc));
        }
        capture(horse, flightFlags(ground, water));
        if (forward) {
            banks.tick(ticks, f.arc, water, () -> waterAhead(mc, horse));
            if (banks.said != null) Routes.LOG.info("[forgeward_routes] swim give-up {}, at {} along", banks.said, Math.round(f.arc));
        }
        if (f.arrived) { end(legs != null ? "home" : "arrived", !walkOnly && Net.ARRIVE_POST.equals(arrive) && HitchArrive.postsReady()); return; }
        if (!hitchAsked && !walkOnly && Net.ARRIVE_POST.equals(arrive) && !RideTo.BACK_ID.equals(routeId) && f.route.length - f.arc <= HitchArrive.ASK_AHEAD) {
            hitchAsked = true; double[] e = f.route.at(f.route.length); HitchArrive.ahead(e[0], e[1], e[2]);
        }
        // Starting up to NEAR away is fine, and riding back to the line brings the limit in with it: it never loosens. Stepping out the
        // limit is the step's own corridor until the horse is past what it went round.
        boolean stepping = stepUntilArc > f.arc;
        if (!stepping) offLimit = Math.min(offLimit, Math.max(OFF_LIMIT, f.off + 4));
        if (water) { swimTicks++; swimLongest = Math.max(swimLongest, swimTicks); } else if (ground) swimTicks = 0;
        if (water && !snapped) { swimBlocks += step; swimBlocksLongest = Math.max(swimBlocksLongest, swimBlocks); } else if (ground) swimBlocks = 0;
        if (f.off > (stepping ? Math.max(offLimit, stepHalf + 4) : offLimit)) {
            if (!swimOn(f, "off the corridor")) { end("off_route", false); return; }
            offLimit = Math.max(offLimit, Math.min(SWIM_OUT_HALF, f.off + 4));
        }

        boolean quiet = !(RoutesClient.TEST && testNoQuietHold) && quiet(speed);
        if (quiet) { quietTicks++; if (!wasQuiet) quietHolds++; }
        wasQuiet = quiet;

        boolean land = false;
        for (double ahead : LAND_AHEAD) {
            double[] q = f.route.at(f.arc + ahead);
            // ClientLevel.hasChunk always answers true (javap): only the chunk cache knows.
            if (!mc.level.getChunkSource().hasChunk(Mth.floor(q[0]) >> 4, Mth.floor(q[2]) >> 4)) land = true;
        }

        // ---- the footing plan ----
        double berth = RoutesClient.HOSTILE_BERTH.get();
        double[][] mobs = mobsNear(mc, f, berth);
        hostileAt = MobCircles.hostileAt(mobs, horse.getX(), horse.getZ());
        boolean mob = false;
        Entity hostileIn = null;
        // While it waits for a mob there's no plan; it still plans only every PLAN_EVERY ticks (5c HV4 planned twice a tick and counted
        // each plan as PLAN_EVERY ticks of waiting, so a 40-tick wait ended after 11). Never from mid-air, as auto-ride: from
        // high up the ground below reads as a drop past the safe fall on every side, and 20 ticks of that ended the ride with "a
        // drop that would hurt". The plan in hand carries the jump or the fall; it plans again on landing.
        boolean inAir = !ground && !water && !horse.isInLava() && !(RoutesClient.TEST && testOldAir);
        if (inAir) airTicks++;
        // A no-way spell plans only every PLAN_EVERY ticks: with no plan it used to plan every tick and count each as PLAN_EVERY, so its
        // 20 ticks were 5.
        boolean oldAir = RoutesClient.TEST && testOldAir;
        boolean due = !inAir && ((plan == null && waitMob == 0 && (noWay == 0 || oldAir)) || ticks - planAt >= PLAN_EVERY || (plan != null && offPlan(x, z)));
        PlanSet pr = null;
        if (job != null && job.isDone()) {
            try { pr = job.get(); } catch (Exception ex) { Routes.LOG.warn("[forgeward_routes] the planner thread failed: {}", ex.toString()); }
            job = null;
            if (pr != null && pr.ride() != rideSeq) { pr = null; staleDropped++; }
        }
        if (pr == null && job == null && due) {
            pr = submitPlans(mc, f, mobs, berth, x, y, z, water);
            planAt = ticks;
        }
        if (pr != null) {
            appliedPlans++;
            plans += pr.made(); planMsMax = Math.max(planMsMax, pr.ms()); planCpuDirect(pr.cpuMs(), pr.ms()); nodesMax = Math.max(nodesMax, pr.nodes());
            Footing.Plan np = pr.np();
            mobs = pr.mobs();
            if (np.status == Footing.MOB) {
                // Is the mob all that's in the way? Plan without it: if that gets through, wait for an animal to move. A hostile with no way
                // round is an obstacle like any other (push-through): no waiting, a no-way spell, then it stops naming it.
                Footing.Plan bare = pr.bare();
                if (bare.status == Footing.GO && MobCircles.hostile(mobs, np.mobHit)) hostileIn = mobEntity(mc, mobs[np.mobHit]);
                if (hostileIn != null) waitMob = 0;
                else if (bare.status == Footing.GO) {
                    mob = true;
                    if (waitMob == 0) { mobWaits++; mobSince = ticks; }
                    waitMob = Math.max(1, ticks - mobSince);
                    if (waitMob >= MOB_WAIT_TICKS) { Entity e = mobEntity(mc, mobs[Math.max(0, np.mobHit)]); if (e != null) { endOn("in_the_way", e); return; } }
                    plan = null;
                } else np = bare;
            } else waitMob = 0;
            if (!mob) {
                if (np.status == Footing.GO) {
                    if (np.escaped && !escaping) {
                        startEscapes++;
                        Routes.LOG.info("[forgeward_routes] start cell: no room overhead for horse and rider where it stands, {} along; planning out from under it ({} round)",
                                Math.round(f.arc), String.format("%.1f", Footing.START_ESCAPE));
                    }
                    if (np.thinEscaped && !thinEscaping) {
                        thinEscapes++;
                        Routes.LOG.info("[forgeward_routes] start cell: a narrow solid in the footprint where the horse stands, {} along; planning out past it ({} round)",
                                Math.round(f.arc), String.format("%.1f", Footing.THIN_ESCAPE));
                    }
                    thinEscaping = np.thinEscaped;
                    if (np.coverEscaped && !coverEscaping) {
                        coverEscapes++;
                        Routes.LOG.info("[forgeward_routes] start cell: under cover lower than horse and rider where it stands, {} along; planning out under it, the rider ducked ({} round)",
                                Math.round(f.arc), String.format("%.1f", Footing.START_ESCAPE));
                    }
                    coverEscaping = np.coverEscaped;
                    if (np.harmEscaped && !harmEscaping) {
                        harmEscapes++;
                        Routes.LOG.info("[forgeward_routes] start cell: in something that hurts where the horse stands, {} along; planning out of it ({} round)",
                                Math.round(f.arc), String.format("%.1f", Footing.HARM_ESCAPE));
                    }
                    harmEscaping = np.harmEscaped;
                    escaping = np.escaped;
                    plan = np; planSide = np.side; noWay = 0; reachNote(np); HorsePlan.publish("route", horse, plan, "cruise");
                }
                else if (np.status == Footing.NO_LAND) { land = true; plan = null; }
                else {
                    if (noWay == 0) { noWays++; stuckSpot("no way through", np); }
                    noWay += PLAN_EVERY;
                    plan = null;
                    if (noWay >= NO_WAY_TICKS) {
                        if (hostileIn != null) { endOn("hostile", hostileIn); return; }
                        // Then stop and name it.
                        boolean atPost = walkOnly && f.route.length - f.arc <= Footing.routeAsk(wide).ahead;
                        if (atPost || (RoutesClient.TEST && testOldStepOut) || !stepOut(np, mobs, x, y, z, water, f)) { endBlocked(np); return; }
                    }
                }
            }
        } else if (waitMob > 0) mob = true;
        if (land) {
            if (waitLand == 0) landWaits++;
            if (++waitLand > LAND_WAIT_TICKS) { end("no_land", false); return; }
        } else waitLand = 0;

        forward = !(quiet || land || mob || noWay > 0);
        if (atStop(f)) forward = false;
        if (plan != null && plan != lastSaidPlan && ticks - lastDetourAt > 100) sayDetour(f);

        // ---- jumping on what's actually ahead ----
        double along = 0, side = 0;
        if (plan != null) { double[] w = plan.where(x, z); along = w[0]; side = w[1]; }
        // 1.3.1 S3: a charge could still start on the tick the horse lands, before the landing below is booked (flying and airborne,
        // ground true), so the new charge reset airborne, the landing was never said, and the delayed release still pending in
        // vanilla went off as the new charge's take-off.
        boolean awaiting = (RoutesClient.TEST && testOldLandTrigger ? flying && !airborne : flying || delayedAt >= 0) && !(RoutesClient.TEST && testOldRetrigger);
        boolean oldPending = RoutesClient.TEST && testOldStalePending;
        float pendingNow = PendingJump.of(horse);
        // 1.3.8 SP: the pending release's life. Ours from the release until TAKE_OFF_TICKS after it (pendingOkUntil, set at the release and at
        // the landing below); past that, a release still pending is stale: dropped, said, counted. Spent by vanilla (pending to 0 with nothing
        // of ours holding it) is the one sure sign a release fired.
        boolean spent = lastPending > 0 && pendingNow == 0;
        if (!oldPending && pendingNow > 0 && !charging && ticks > pendingOkUntil) {
            PendingJump.clear(horse);
            staleReleases++;
            Routes.LOG.info("[forgeward_routes] jump: a stale release dropped (pending {}, {} ticks past its window, {}), at {} along", String.format("%.2f", pendingNow),
                    pendingOkUntil < 0 ? "none" : String.valueOf(ticks - pendingOkUntil), water ? "in water" : ground ? "on the ground" : "in the air", String.format("%.1f", f.arc));
            if (delayedAt >= 0 || delayedRelease) { delayedAt = -1; delayedRelease = false; }
            pendingNow = 0;
        }
        lastPending = pendingNow;
        if (!oldPending && pendingNow > 0) awaiting = true;   // never a new charge on top of a release vanilla still holds
        if (ground && !airborne) groundY = y;
        if (plan != null && ground && !water && !charging && !awaiting && forward) {
            int ji = plan.nextJump(along);
            if (ji > 0) {
                Footing.Point jp = plan.pts.get(ji);
                boolean hop = jp.edge == Footing.E_HOP;
                // The jump node is the first whose footprint reaches the higher ground: the face is a little ahead of the horse's front there.
                double front = hop ? plan.pts.get(ji - 1).along - along : jp.along - along - 0.25;
                double target;
                int chargeKeys = chargeFor(fh, jp, hop ? jp.along - plan.pts.get(ji - 1).along : 0, speed);
                double power = fh.jumpPower * Footing.chargeScale(chargeKeys);
                if (hop) target = RoutesClient.TEST && testOldHopTarget ? HOP_TARGET : HOP_TARGET + fh.half;
                else { double[] t = Footing.takeOff(fh, power, jp.rise, speed); target = Double.isNaN(t[0]) ? 0.3 : Math.min(t[1], t[0] + 0.4); }
                double run = speed * (chargeKeys + 1);
                // 1.2.5 J1: a face that shows with less room than this speed's run-up and take-off (a re-plan at 8.3 b/s put a +3 face 2.6
                // ahead, against 4.6 + 2.7) used to start a charge anyway; the horse went up the face before the release and the
                // jump was lost.
                boolean late = Footing.lateFace(front, run, target, hop, speed) && !(RoutesClient.TEST && testOldLateJump);
                if (late && front < 14) {
                    if (!jumpEasing) {
                        lateJumps++;
                        Routes.LOG.info("[forgeward_routes] jump: the face showed late, {} ahead with {} needed at {} b/s ({} {}, {} off the line): jumpEasing off for a run it can charge",
                                String.format("%.1f", front), String.format("%.1f", run + target), String.format("%.1f", speed * 20), faceName(jp),
                                String.format("%+.1f", jp.rise), String.format("%.1f", f.off));
                    }
                    jumpEasing = true;
                    forward = false;
                } else if (front - run <= target && front < 14 && !hop && !(RoutesClient.TEST && testOldCover) && (coverWhat = coverAbove(mc, front, jp.rise)) != null) {
                    jumpEasing = false;
                    if (!coverHeld) {
                        coverHolds++;
                        Routes.LOG.info("[forgeward_routes] jump held: {} over the take-off would take the rider's head on the way up (a {} jump, {} off the line); a stuck spot",
                                coverWhat, String.format("%+.1f", jp.rise), String.format("%.1f", f.off));
                    }
                    coverHeld = true;
                } else if (hop && front < 0 && front - run <= target && !(RoutesClient.TEST && testOldLateHop) && y < plan.pts.get(ji - 1).floor - LATE_HOP_BELOW) {
                    // 1.3.8 LH: the take-off is behind the horse and the horse is down in the gap: no hop from here; the plan from where it stands decides.
                    jumpEasing = false;
                    lateHopsHeld++;
                    Routes.LOG.info("[forgeward_routes] jump: a hop not fired: its take-off is {} behind the front and the horse is {} under it ({}), at {} b/s; planning from here",
                            String.format("%.1f", -front), String.format("%.1f", plan.pts.get(ji - 1).floor - y), water ? "in water" : "on lower ground", String.format("%.1f", speed * 20));
                    plan = null;
                } else if (front - run <= target && front < 14) {
                    jumpEasing = false;
                    if (hop) {   // 1.3.8 ER: where the take-off point is, to let go there
                        Footing.Point tp = plan.pts.get(ji - 1);
                        double ex = jp.x - tp.x, ez = jp.z - tp.z, el = Math.max(1e-6, Math.hypot(ex, ez));
                        hopTx = tp.x; hopTz = tp.z; hopDx = ex / el; hopDz = ez / el; hopTarget = target;
                    } else hopTarget = -1;
                    chargeLeft = chargeKeys; chargeHeld = 0; lastKeys = chargeKeys; plannedTop = Footing.jumpHeight(power); lastJumpRise = jp.rise;
                    if (chargeKeys < CHARGE) jumpsSized++;
                    jumpsDone++;
                    if (hop) { jumpsHop++; hopSpeedMax = Math.max(hopSpeedMax, speed * 20); } else jumpsObstacle++;
                    trigSpeed = speed; trigHop = hop;
                    if (hop && front < 0) { lateHops++; Routes.LOG.info("[forgeward_routes] jump: a hop triggered with the front already {} past the edge, at {} b/s", String.format("%.1f", -front), String.format("%.1f", speed * 20)); }
                    takeOffArc = f.arc;
                    flying = true; airborne = false;
                    String trigger = hop ? "a gap" : speed < 0.05 ? "standing at the face" : "the ground ahead";
                    double hint = f.nextJumpArc() - f.arc;
                    // 1.2.5 J3: the block it lands on past the face and the horse's offset off the line (never a position), so a face no offline
                    // read finds is named next time.
                    Routes.LOG.info("[forgeward_routes] jump: trigger {}, {} {}, face {} ahead of the front, take-off planned {} before it, speed {} b/s, recorded jump {}, onto {}, {} off the line, charge {} key ticks (scale {}, top {})",
                            trigger, hop ? "gap, landing" : "obstacle", String.format("%+.1f", jp.rise), String.format("%.1f", front), String.format("%.1f", target),
                            String.format("%.1f", speed * 20), hint > 1e6 ? "none ahead" : String.format("%.1f on", hint),
                            faceName(jp), String.format("%.1f", f.off), chargeKeys, String.format("%.2f", Footing.chargeScale(chargeKeys)), String.format("%.1f", Footing.jumpHeight(power)));
                } else jumpEasing = false;
            }
        }
        if (charging && plan != null) {
            int ji = plan.nextJump(along - 1);
            double front = ji > 0 ? plan.pts.get(ji).along - along - 0.25 : 99;
            // At the face already with a full charge: go now. A horse against the face still climbs it (it keeps going up as it presses on).
            // 1.3.0 S4: only the old rule lets go a tick early (a 0.8 jump); the full CHARGE is held now.
            if (RoutesClient.TEST && testOldEarlyRelease && front <= 0.15 && chargeHeld >= 9 && chargeLeft > 0) {
                Routes.LOG.info("[forgeward_routes] jump: let go early, at the face after {} ticks of charge", chargeHeld);
                chargeLeft = 0;
            }
        }
        // 1.3.8 ER: a gap hop's charge is let go at the take-off point (the horse's middle hopTarget short of the last ground before the gap),
        // whatever the count: a horse speeding up reaches it before the count runs out.
        if (charging && chargeLeft > 0 && hopTarget >= 0 && ground && !airborne && !(RoutesClient.TEST && testOldEdgeRelease)) {
            double d = (hopTx - x) * hopDx + (hopTz - z) * hopDz;
            if (d <= hopTarget) {
                edgeReleases++;
                Routes.LOG.info("[forgeward_routes] jump: let go at the take-off point after {} of {} key ticks, at {} b/s (triggered at {})",
                        chargeHeld, chargeHeld + chargeLeft, String.format("%.1f", speed * 20), String.format("%.1f", trigSpeed * 20));
                lastKeys = Math.max(1, chargeHeld);
                chargeLeft = 0;
            }
        }
        if (flying && !airborne && !ground) {
            airborne = true;
            takeOffs++;
            rideFlags |= Route.withScale(Route.F_JUMP, 10) & 255;
            Routes.LOG.info("[forgeward_routes] jump: off the ground at {} along, {} after it began charging", String.format("%.1f", f.arc), String.format("%.1f", f.arc - takeOffArc));
            takeOffArc = f.arc;
            takeOffX = x; takeOffZ = z;
            takeOffY = groundY; apexY = y;
            // 1.2.5 J2: off the ground before the release (up the face, not a jump): the release comes in the air and does nothing. Said and counted.
            // 1.3.0 S3: the release still comes, in the air, and vanilla keeps it pending until the horse lands: a hop then, not a loss yet.
            if (chargeLeft > 0) {
                delayedRelease = true;
                earlyLeaves++;
                Routes.LOG.info("[forgeward_routes] jump delayed: off the ground before the release, {} ticks into the charge; the release fires on landing", chargeHeld);
            }
        }
        if (flying && airborne) apexY = Math.max(apexY, y);
        if (flying && airborne && (ground || water)) {
            flying = false;
            airborne = false;
            landings++;
            releasedAt = -1;
            rideFlags |= Route.F_LAND;
            // 1.3.0 S5: the charge with each landing, so the full pack shows it: key ticks, scale, planned and measured top, the fall.
            Routes.LOG.info("[forgeward_routes] jump: down at {} along, flew {}, top {} over the take-off, landed {} against it, fell {} from the top; charge {} key ticks (scale {}), planned top {}{}",
                    String.format("%.1f", f.arc), String.format("%.1f", f.arc - takeOffArc),
                    String.format("%.1f", apexY - takeOffY), String.format("%+.1f", y - takeOffY), String.format("%.1f", apexY - y),
                    lastKeys, String.format("%.2f", lastKeys > 0 ? Footing.chargeScale(lastKeys) : 0f), String.format("%.1f", plannedTop), apexY - y > 6 ? " (a fall past 6: it hurts)" : "");
            if (apexY - y > 6) fallsPast6++;
            {   // 1.3.7: the flight against the models
                double flown = Math.hypot(x - takeOffX, z - takeOffZ), rise = y - takeOffY, power = fh.jumpPower * (lastKeys > 0 ? Footing.chargeScale(lastKeys) : 1f), push = 0.4 * (lastKeys > 0 ? Footing.chargeScale(lastKeys) : 1f);
                double fm = Footing.reach(power, trigSpeed, push, 1, rise), hm = Footing.reach(power, trigSpeed, push, Footing.HOP_SPEED, rise);
                Routes.LOG.info("[forgeward_routes] jump flight: {} at {} b/s, flew {} in a straight line, landing {}; the flight model {}, the hop model {}", trigHop ? "a hop" : "an obstacle jump",
                        String.format("%.1f", trigSpeed * 20), String.format("%.1f", flown), String.format("%+.1f", rise), Double.isNaN(fm) ? "never comes down there" : String.format("%.1f", fm), Double.isNaN(hm) ? "never comes down there" : String.format("%.1f", hm));
                if (flown >= 1 && !Double.isNaN(fm) && fm > 0.1) { double[] a = FLIGHT[trigHop ? 1 : 0]; double q = flown / fm; a[0]++; a[1] += q; a[2] = Math.min(a[2], q); a[3] = Math.max(a[3], q); }
            }
            if (f.arc - takeOffArc > 0.5) topErrMax = Math.max(topErrMax, Math.abs(apexY - takeOffY - plannedTop));   // 1.3.2 JM: the model against the measured top
            if (delayedRelease) {
                delayedRelease = false;
                if (!oldPending && water && !ground) {
                    // 1.3.8 SP: a hop's release kept for landing never fires in water (vanilla waits for ground): it is dropped now, not carried.
                    pendingOkUntil = ticks - 1;
                    if (PendingJump.of(horse) > 0) {
                        PendingJump.clear(horse); staleReleases++; lastPending = 0;
                        Routes.LOG.info("[forgeward_routes] jump: the delayed release dropped: it landed in water, at {} along", String.format("%.1f", f.arc));
                    }
                } else {
                    delayedAt = ticks;
                    if (pendingOkUntil == Integer.MAX_VALUE) pendingOkUntil = ticks + TAKE_OFF_TICKS + 2;
                }
            }
            if (!oldPending && pendingOkUntil == Integer.MAX_VALUE) pendingOkUntil = water && !ground ? ticks - 1 : ticks + TAKE_OFF_TICKS + 2;
        }
        // 1.3.0 S3: the delayed release fires as a hop within TAKE_OFF_TICKS of landing, or the jump is lost after all.
        if (delayedAt >= 0) {
            if (oldPending ? !ground && !water : spent) {   // 1.3.8 SP: fired only when vanilla spent it (1.3.7: off the ground and out of the water, bobbing included)
                delayedHops++;
                delayedAt = -1;
                Routes.LOG.info("[forgeward_routes] jump: the delayed release fired, off the ground again at {} along", String.format("%.1f", f.arc));
            } else if (ticks - delayedAt > TAKE_OFF_TICKS) {
                jumpsLost++;
                delayedAt = -1;
                Routes.LOG.info("[forgeward_routes] jump lost: the delayed release never fired, {} ticks after landing at {} along", TAKE_OFF_TICKS, String.format("%.1f", f.arc));
            }
        }
        // 1.2.5 J2: released on the ground and never left it: no take-off within TAKE_OFF_TICKS of the release. Said, counted, and let go of, so the
        // plan can trigger again.
        if (flying && !airborne && releasedAt >= 0 && ticks - releasedAt > TAKE_OFF_TICKS && ground) {
            jumpsLost++;
            flying = false;
            releasedAt = -1;
            Routes.LOG.info("[forgeward_routes] jump lost: no take-off {} ticks after the release, at {} along", TAKE_OFF_TICKS, String.format("%.1f", f.arc));
        }
        boolean wasCharging = charging;
        charging = chargeLeft > 0;
        if (wasCharging && !charging && flying && !airborne) releasedAt = ticks;
        // 1.3.8 SP: the release's window. On the ground: TAKE_OFF_TICKS (and 2 for the key to reach vanilla). In the air: until it lands (above).
        if (wasCharging && !charging) pendingOkUntil = airborne ? Integer.MAX_VALUE : ticks + TAKE_OFF_TICKS + 2;
        if (charging) { chargeLeft--; chargeHeld++; }

        // ---- steering: pursue the plan, look further the faster it goes, and lean against a current ----
        double aimX = f.aimX, aimZ = f.aimZ;
        if (plan != null) {
            double look = MobCircles.look(Mth.clamp(1.5 + speed * 20 * 0.35, 2.5, 7.0), hostileAt);
            double[] a = plan.at(along + look), b = plan.at(along + look + 0.5);
            if (water) drift = Mth.clamp(drift + side * 0.1, -20, 20);
            else drift *= 0.9;
            double dx = b[0] - a[0], dz = b[2] - a[2], dl = Math.max(1e-6, Math.hypot(dx, dz));
            double lean = RoutesClient.TEST && testNoLean ? 0 : Mth.clamp(drift * 0.15, -3, 3);
            aimX = a[0] + dz / dl * lean;   // the right-hand normal is (-dz, dx): pushed right, aim left
            aimZ = a[2] - dx / dl * lean;
        }
        double dx = aimX - x, dz = aimZ - z;
        if (dx * dx + dz * dz > 0.01) {
            float target = (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90F;
            float rate = ground || water ? YAW_RATE : YAW_RATE_AIR;
            float off = Mth.wrapDegrees(target - yaw);
            yaw = Footing.steer(yaw, target, rate);
            // Facing away at the start or after a snap-back: turn first. Moving off while turning swings a horse wide of the line.
            if (turningIn) {
                if (Math.abs(off) < 20) turningIn = false;
                else if (ground && !charging) forward = false;
            }
        }

        // Stuck: pressing on and going nowhere. Each hop's top moved y over 1 from the anchor, so the anchor reset every hop and the 80
        // ticks never ran out.
        boolean oldAnchor = RoutesClient.TEST && testOldStuckAnchor;
        boolean rose = oldAnchor ? Math.abs(y - anchorY) > 1 : ground && Math.abs(y - anchorY) > 1;
        boolean pressing = forward || jumpEasing && !(RoutesClient.TEST && testOldEaseAnchor);   // 1.3.6: easing for a run-up still presses on
        if (!pressing || Math.hypot(x - anchorX, z - anchorZ) > 1 || rose) {
            anchorX = x; anchorY = y; anchorZ = z; anchorTick = ticks; anchorJumps = jumpsDone;
        } else if (ticks - anchorTick > STUCK_TICKS || !oldAnchor && jumpsDone - anchorJumps >= STUCK_JUMPS || coverHeld) {
            boolean byJumps = !oldAnchor && jumpsDone - anchorJumps >= STUCK_JUMPS, byCover = coverHeld;
            if (byJumps) Routes.LOG.info("[forgeward_routes] stuck-spot: {} jumps fired in {} ticks without moving a block", jumpsDone - anchorJumps, ticks - anchorTick);
            stuckFires++;
            if (firstStuckJumps < 0) firstStuckJumps = jumpsDone - anchorJumps;
            anchorJumps = jumpsDone; coverHeld = false;
            String what = inTheWay(mc);
            Routes.LOG.info("[forgeward_routes] stuck-spot: pressing on, going nowhere for {} ticks{}, {} along of {}: {}", ticks - anchorTick,
                    byCover ? " (a jump held for cover)" : byJumps ? " (its jumps got nowhere)" : "", Math.round(f.arc), Math.round(f.route.length), what);
            boolean wideMark = (byJumps || byCover) && !(RoutesClient.TEST && testOldCover);
            if (!(RoutesClient.TEST && testOldStepOut) && markStuck(f, wideMark)) { anchorX = x; anchorY = y; anchorZ = z; anchorTick = ticks; return; }
            // (b): tries spent but still swimming: mark again and keep riding for land rather than leave the rider in the water.
            if (water && swimOn(f, "stuck at a bank") ) { stepTries = 0; markStuck(f, false); anchorX = x; anchorY = y; anchorZ = z; anchorTick = ticks; return; }
            Routes.LOG.info("[forgeward_routes] blocked: {}", what);
            lastEndWhat = "stuck: " + what;
            { double yr = Math.toRadians(horse.getYRot()); lastRefusedAt = new double[] {horse.getX() - Math.sin(yr) * 1.5, horse.getZ() + Math.cos(yr) * 1.5}; }   // the face ahead
            end("blocked", false);
            return;
        }

        // ---- the gait: the rider's, or a gallop at full speed; slower only for tight turns and rough ground, never before a jump ----
        if (ground && !charging && gear > 0 && ticks - gearChangedAt > 30 && speed > 0.05) topEst = topEst * 0.9 + speed / FRAC[gear] * 0.1;
        int target = fullSpeed ? Follower.GALLOP : wantGear;
        // A walk stretch caps it (the rider may go slower, never faster); a full-speed stretch gallops.
        String sg = gaitAt(f.arc);
        int si = rideArcs == null ? -1 : Edit.stretchAt(rideArcs, f.arc);
        if (si != lastStretch) { lastStretch = si; if (si >= 0) Routes.LOG.info("[forgeward_routes] stretch {} of {} at {} along: {} {}{}", si + 1, rideArcs.length, Math.round(f.arc), rideOrder.get(si).corridor, rideOrder.get(si).gait, rideOrder.get(si).learn ? " learn" : " lock"); }
        if (Edit.FULL.equals(sg)) target = Follower.GALLOP;
        else if (Edit.WALK.equals(sg)) target = Math.min(target, Follower.WALK);
        double brake = 4 + speed * 25, cap = 1e9;
        if (plan != null) {
            double bend = plan.bend(along, along + brake);
            cap = bend > 110 ? 0.15 : bend > 55 ? 0.25 : bend > 25 ? 0.40 : 1e9;
            int rough = 0;
            for (Footing.Point q : plan.pts) if (q.along > along && q.along < along + brake && Math.abs(q.rise) > 0.6) rough++;
            if (rough >= 3) cap = Math.min(cap, 0.40);
        } else cap = f.gearCap <= Follower.WALK ? 0.15 : f.gearCap == Follower.TROT ? 0.25 : f.gearCap == Follower.CANTER ? 0.40 : 1e9;
        while (target > Follower.WALK && topEst * FRAC[target] > cap) target--;
        int radius = RoutesClient.PREGEN_RADIUS.get();
        if (x * x + z * z > (double) radius * radius) target = Math.min(target, Follower.CANTER);
        // A jump needs its pace: at least a canter for the last 12 blocks before one, the planner's or the recording's, and in the air.
        int nj = plan == null ? -1 : plan.nextJump(along);
        boolean jumpNear = nj > 0 && plan.pts.get(nj).along - along <= JUMP_NEAR || f.nextJumpArc() - f.arc <= JUMP_NEAR || !ground && !water;
        if (jumpNear) target = Math.max(target, Follower.CANTER);
        else if (walkOnly) target = Math.min(target, Follower.WALK);
        if (target != gear && (target < gear || ticks - gearChangedAt >= 20)) {
            if (target < gear) slowed++;
            gear = Gait.set(horse, gear, target);
            gearChangedAt = ticks;
        }

        if (RoutesClient.SS) SsLink.ease(yaw);

        if (ticks % 40 == 0) {
            if (land) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.waiting_land"));
            else if (mob) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.waiting_mob"));
            else RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.status", name, Math.round(f.route.length - f.arc)));
        }
    }

    private static int flightFlags(boolean ground, boolean water) {
        int fl = rideFlags | (water ? Route.F_WATER : 0);
        return fl;
    }

    private static boolean offPlan(double x, double z) {
        if (plan == null) return true;
        double[] w = plan.where(x, z);
        return Math.abs(w[1]) > 1.2 || w[0] > plan.length() - 6;
    }

    // ---- 1.3.0: the planner thread ----
    private static final java.util.concurrent.ExecutorService PLANNER = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "forgeward-routes-planner");
        t.setDaemon(true);
        return t;
    });
    public static boolean testOldSyncPlan;
    public static boolean testOldFreshMaker;
    private static Footing.Maker workerMaker;   // the planner thread's only; kept for one ride
    private static int workerRide = -1;
    private static java.util.concurrent.Future<PlanSet> job;
    private static int rideSeq, appliedPlans, staleDropped, mainN;
    private static float[] mainMs = new float[256];
    private static double copyMsMax; private static long sectionsSum;
    public static double lastMainP95 = -1, lastMainMax = -1;
    /**
     * 1.3.2 PT: each round's own CPU time on the main thread, and the slowest round's parts (mobs and asks, the route box, the
     * block copy, the hand-off), so a pause (GC, a lost time slice) reads apart from our work. The PT row judges the CPU max;
     * the wall max is INFO beside its parts.
     */
    private static float[] mainCpuMs = new float[256];
    public static double lastMainCpuP95 = -1, lastMainCpuMax = -1;
    private static double worstWall = -1; private static String worstParts = "none";

    /** What one planning round made: the plan to use, the mobs it was made against, the plan without mobs (MOB only), and its cost. */
    record PlanSet(Footing.Plan np, double[][] mobs, Footing.Plan bare, double ms, double cpuMs, int nodes, int made, int ride) {}

    /** The round as the main thread used to run it: with the hostiles' berth, then past a hostile closer, then without any mob. */
    private static boolean atSpot(double x, double z) {
        if (Math.hypot(x - goal[0], z - goal[1]) <= HitchArrive.END_SLACK) return true;
        if (plan == null || !plan.toSpot || plan.pts.isEmpty()) return false;
        Footing.Point e = plan.pts.get(plan.pts.size() - 1);
        return Math.hypot(x - e.x, z - e.z) <= HitchArrive.END_SLACK;
    }

    private static PlanSet runPlans(Footing.Maker mk, Route route, Footing.Horse h, Footing.Ask a1, Footing.Ask a2, Footing.Ask a3, double[][] mobs, double[][] tight,
                                    double berth, double x, double y, double z, boolean water, double arc, int ride) {
        long t0 = System.nanoTime(), c0 = cpuNanos();
        int made = 1;
        Footing.Plan np = Footing.planBest(mk, route, h, a1, x, y, z, water, arc);
        if (a1.stray > 0 && np.status == Footing.GO) np.whyShort = Footing.whyShort(mk, route, h, a1, np);   // 1.3.0: why it went no further out
        double[][] used = mobs;
        // A hostile's berth leaves no way: pass it closer (its body alone) before calling it in the way.
        if (np.status == Footing.MOB && berth > 0 && MobCircles.hostile(mobs, np.mobHit)) {
            made++;
            Footing.Plan np2 = Footing.planBest(mk, route, h, a2, x, y, z, water, arc);
            if (np2.status != Footing.MOB || !MobCircles.hostile(tight, np2.mobHit)) { np = np2; used = tight; }
        }
        Footing.Plan bare = null;
        if (np.status == Footing.MOB) { made++; bare = Footing.planBest(mk, route, h, a3, x, y, z, water, arc); }
        double ms = (System.nanoTime() - t0) / 1e6;
        return new PlanSet(np, used, bare, ms, CPU_ON ? (cpuNanos() - c0) / 1e6 : -1, Math.max(np.expanded, bare == null ? 0 : bare.expanded), made, ride);
    }

    private static PlanSet submitPlans(Minecraft mc, Follower f, double[][] mobs, double berth, double x, double y, double z, boolean water) {
        long t0 = System.nanoTime(), c0 = cpuNanos();
        double[][] tight = mobsNear(mc, f, 0), none = new double[0][];
        Footing.Ask a1 = makeAsk(mobs, water, f.arc), a2 = makeAsk(tight, water, f.arc), a3 = makeAsk(none, water, f.arc);
        if (ticks % 200 == 0) maker.forget();
        Route route = follower.route;
        Footing.Horse h = fh;
        double arc = f.arc;
        int ride = rideSeq;
        // 1.3.6: stuck marks under the horse where it stands are lifted here, before the planner thread copies them.
        int lifted = maker.unmarkUnder(h, x, z);
        if (lifted > 0) { marksLifted += lifted; Routes.LOG.info("[forgeward_routes] stuck marks: {} under the horse lifted (it stands there now), {} left", lifted, maker.nogoCount()); }
        long tAsk = System.nanoTime();
        if (RoutesClient.TEST && testOldSyncPlan) return runPlans(maker, route, h, a1, a2, a3, mobs, tight, berth, x, y, z, water, arc, ride);
        // The box the plan can reach: the route from just behind to the look ahead, its width either side, and the column reads' height.
        double reach = a1.half + a1.stray + 4, lo = y, hi = y, bx0 = x, bx1 = x, bz0 = z, bz1 = z;
        for (double a = Math.max(0, arc - 6); a <= Math.min(route.length, arc + a1.ahead + 6); a += 2) {
            double[] p = route.at(a);
            bx0 = Math.min(bx0, p[0]); bx1 = Math.max(bx1, p[0]); bz0 = Math.min(bz0, p[2]); bz1 = Math.max(bz1, p[2]); lo = Math.min(lo, p[1]); hi = Math.max(hi, p[1]);
        }
        long tBox = System.nanoTime();
        SnapshotProbe sp = new SnapshotProbe(mc.level, Mth.floor(bx0 - reach), Mth.floor(lo) - 12, Mth.floor(bz0 - reach), Mth.floor(bx1 + reach), Mth.floor(hi) + 16, Mth.floor(bz1 + reach));
        java.util.Set<Long> marks = new java.util.HashSet<>(maker.nogo);
        final Edit.Areas areas = maker.areas;
        double ex = maker.escapeX, ez = maker.escapeZ, er = maker.escapeR;
        boolean forgetNow = ticks % 200 == 0, fresh = RoutesClient.TEST && testOldFreshMaker;
        final double[] g = walkOnly ? goal : null;
        copyMsMax = Math.max(copyMsMax, sp.copyMs); sectionsSum += sp.sectionsCopied;
        long tCopy = System.nanoTime();
        job = PLANNER.submit(() -> {
            Footing.Maker mk;
            if (fresh) { mk = Footing.Maker.forkMarks(sp, marks, ex, ez, er); mk.areas = areas; }
            else {
                if (workerMaker == null || workerRide != ride) { workerMaker = new Footing.Maker(sp); workerRide = ride; }
                mk = workerMaker;
                mk.use(sp, marks, ex, ez, er);
                mk.areas = areas;
                if (forgetNow) mk.forget();
            }
            if (g != null) mk.goalThin(g[0], g[1], g[2]); else mk.goalThin(0, 0, 0);
            return runPlans(mk, route, h, a1, a2, a3, mobs, tight, berth, x, y, z, water, arc, ride);
        });
        long t1 = System.nanoTime();
        if (mainN == mainMs.length) { mainMs = java.util.Arrays.copyOf(mainMs, mainN * 2); mainCpuMs = java.util.Arrays.copyOf(mainCpuMs, mainN * 2); }
        double wall = (t1 - t0) / 1e6;
        mainCpuMs[mainN] = CPU_ON ? (float) ((cpuNanos() - c0) / 1e6) : -1;
        if (wall > worstWall) {
            worstWall = wall;
            worstParts = String.format(java.util.Locale.ROOT, "%.1f ms wall, CPU %.1f ms: mobs and asks %.1f, route box %.1f, block copy %.1f, hand-off %.1f", wall, mainCpuMs[mainN],
                    (tAsk - t0) / 1e6, (tBox - tAsk) / 1e6, (tCopy - tBox) / 1e6, (t1 - tCopy) / 1e6);
        }
        mainMs[mainN++] = (float) wall;
        return null;
    }

    private static void planCpuDirect(double cpuMs, double wallMs) {
        if (planCpuN == planCpuMs.length) { planCpuMs = java.util.Arrays.copyOf(planCpuMs, planCpuN * 2); planWallMs = java.util.Arrays.copyOf(planWallMs, planCpuN * 2); }
        planCpuMs[planCpuN] = (float) cpuMs;
        planWallMs[planCpuN++] = (float) wallMs;
    }

    private static double reachFar, reachLimMin = 1e9, reachLimMax, reachStray;
    private static String reachWhy, reachWhyLast;
    public static double lastReachFar, lastReachLimMin, lastReachLimMax;
    public static String lastReachWhy, lastReachWhyLast;
    private static void reachNote(Footing.Plan np) {
        if (np.limit >= 0) { reachLimMin = Math.min(reachLimMin, np.limit); reachLimMax = Math.max(reachLimMax, np.limit); }
        double pf = 0;
        for (Footing.Point q : np.pts) pf = Math.max(pf, Math.abs(q.off));
        if (pf >= reachFar - 1e-6 && np.whyShort != null) reachWhy = np.whyShort;   // the furthest-reaching plan's reason
        if (np.whyShort != null) reachWhyLast = np.whyShort;
        reachFar = Math.max(reachFar, pf);
    }

    private static Footing.Ask makeAsk(double[][] mobs, boolean water, double arc) {
        Footing.Ask ask = Footing.routeAsk(wide);
        banks.apply(ask);
        if (!MobCircles.testOldCap) ask.side = planSide;
        ask.half = half;
        boolean trail = Net.TRAIL.equals(corridorAt(arc));
        if (trail) { ask.half = TRAIL_HALF; ask.pull = 0.8; ask.straightTol = 0.5; ask.back = 1e9; ask.sideCost = Footing.SIDE_COST; }
        if (trail && !(RoutesClient.TEST && testOldTrailBend) && bendAhead(follower.route, arc, 16) > 45) { ask.half = TRAIL_BEND_HALF; ask.pull = 1.6; trailBendPlans++; }
        // 1.3.0 2D: a route that learns (Wide, not locked, not a home leg) may stray a little past its width; see Footing.STRAY.
        if (!trail && wide && legs == null && RoutesClient.STRAY_PAST_WIDTH.get() && !(RoutesClient.TEST && Footing.testOldStray)) ask.stray = Footing.STRAY;
        if (stepUntilArc > arc) stepAsk(ask, stepHalf, stepAhead);
        if (water) Footing.swimAsk(ask);   // 1.2.5 W: a longer look while swimming, for a bank it can climb near the line
        ask.mobs = mobs;
        reachStray = ask.stray;
        return ask;
    }

    /** Mobs near the corridor ahead (MobCircles): animals, horses and players by their body, hostiles with a berth. Never the rider or this horse. */
    private static double[][] mobsNear(Minecraft mc, Follower f, double berth) {
        double[] a = f.route.at(f.arc), b = f.route.at(f.arc + 4);
        double dx = b[0] - a[0], dz = b[2] - a[2], l = Math.max(1e-6, Math.hypot(dx, dz));
        return MobCircles.near(mc, horse, (wide ? 24 : 20) + half, dx / l, dz / l, berth, fh.half, seen, MobCircles.chargeReady(horse), half);
    }

    /**
     * Never in this horse's way: the horse itself, its rider and anyone else aboard it at any depth, whatever it is riding, and anyone
     * riding a living mount (the mount is the one in the way and is named; 5c HV4 named another player sitting on their horse).
     */
    public static boolean notInTheWay(Entity e, Entity horse, Entity rider) {
        if (e == horse || e == rider) return true;
        if (horse.hasIndirectPassenger(e) || e.hasIndirectPassenger(horse)) return true;
        if (rider != null && e.getUUID().equals(rider.getUUID())) return true;
        return e.getVehicle() instanceof LivingEntity;
    }

    private static Entity mobEntity(Minecraft mc, double[] m) { return m == null || m.length < 4 ? null : mc.level.getEntity((int) m[3]); }

    private static Footing.Plan lastSaidPlan;

    /** A short message when the plan leaves the line to go round something, naming it. */
    private static void sayDetour(Follower f) {
        lastSaidPlan = plan;
        double worst = 0;
        double all = 0;
        for (Footing.Point q : plan.pts) { if (q.along < 10) worst = Math.max(worst, q.off); all = Math.max(all, q.off); }
        if (worst < 1.0) return;
        String what = null; Component named = null; int[] at = null;
        for (double s = 0.5; s <= 10 && named == null; s += 0.5) {
            double[] q = f.route.at(f.arc + s);
            double[] n = maker.node(fh, f.route, q[0], q[2], f.arc + s);
            if (n[0] != Footing.OK) { named = probe.name((int) n[4], (int) n[5], (int) n[6]); what = probe.id((int) n[4], (int) n[5], (int) n[6]); at = new int[] {(int) n[4], (int) n[5], (int) n[6]}; }
        }
        if (named == null) {
            for (double[] m : mobsNear(Minecraft.getInstance(), f, 0)) {
                double[] a = f.route.at(f.arc), b = f.route.at(f.arc + 10);
                if (toSegment(m[0], m[1], a, b) < m[2] + 1) {
                    Entity e = mobEntity(Minecraft.getInstance(), m);
                    if (e != null) { named = e.getType().getDescription(); what = e.getType().getDescriptionId(); break; }
                }
            }
        }
        if (named == null) return;
        detours++;
        lastDetourAt = ticks;
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.detour", named));
        // The whole plan's worst, not the first 10 blocks' (5b HZ said 1.5 for a detour that needed 2.6: magma 3 wide, plus the footprint and the harm margin).
        Routes.LOG.info("[forgeward_routes] detour: going round {}, up to {} off the line on this plan", what, String.format("%.1f", all));
        if (at != null) sendMark(at, what, "detour");
    }

    private static int marksSent;
    private static void sendMark(int[] at, String block, String what) {
        if (routeId == null || HOME_ID.equals(routeId) || RideTo.P2P_ID.equals(routeId) || marksSent >= 8) return;
        var c = Minecraft.getInstance().getConnection();
        if (c == null || !c.hasChannel(Net.Op.TYPE)) return;
        marksSent++;
        String arg = at[0] + "," + at[1] + "," + at[2] + "," + block + "," + what;
        if (arg.length() > Routes.MAX_NAME * 4) arg = arg.substring(0, Routes.MAX_NAME * 4);
        PacketDistributor.sendToServer(new Net.Op("mark", routeId, arg));
    }

    /** A movement or jump key: the rider has the reins until they let go for RESUME_TICKS. Their gait carries on, as a takeover's did. */
    private static void pause(LocalPlayer p) {
        paused = true; pauses++;
        pauseKeyAt = pauseStart = ticks;
        pauseLeaveArc = follower.arc;
        preSpeed = moved / Math.max(1, ticks);
        pauseStill = 0; detourStill = 0; pauseMoving = 0; detourHit = false; dn = 0;
        dcap();
        if (gear != origGear) gear = Gait.set(horse, gear, origGear);
        plan = null; forward = false; charging = false; chargeLeft = 0; flying = false; airborne = false;
        HorsePlan.publish("route", horse, null, "off");
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.paused"));
        Routes.LOG.info("[forgeward_routes] paused: \"{}\" {} along of {}, the rider's keys; it carries on {} ticks after the last key", name, Math.round(follower.arc), Math.round(follower.route.length), RESUME_TICKS);
    }

    private static void pausedTick(Minecraft mc, LocalPlayer p, boolean keys) {
        double x = horse.getX(), z = horse.getZ();
        double sp = Math.hypot(x - prevX, z - prevZ);
        prevX = x; prevY = horse.getY(); prevZ = z;
        if (keys) {
            pauseKeyAt = ticks;
            pauseStill = sp < 0.03 ? pauseStill + 1 : 0;
            detourStill = Math.max(detourStill, pauseStill);
            pauseMoving = ticks - pauseStart;
        } else if (sp >= 0.03) pauseMoving++;   // a cruising gait carries on after the keys: that's still the detour
        dcap();
        if (p.hurtTime > hurtPlayer || horse.hurtTime > hurtHorse) detourHit = true;
        hurtPlayer = p.hurtTime; hurtHorse = horse.hurtTime;
        capture(horse, horse.isInWater() ? Route.F_WATER : 0);
        lastYaw = p.getYRot();
        if (ticks - pauseKeyAt >= RESUME_TICKS) resume(p);
    }

    /** Carries on from where the horse is: back to the line within NEAR, or the ride has ended and it says so. */
    private static void resume(LocalPlayer p) {
        double[] near = Follower.nearest(forwardRoute, horse.getX(), horse.getY(), horse.getZ());
        if (near[1] > NEAR) {
            lastEndWhat = Math.round(near[1]) + " blocks from the route";
            endArgs = new Object[] {Math.round(near[1])};
            Routes.LOG.info("[forgeward_routes] not carrying on: {} blocks from \"{}\", over {}", Math.round(near[1]), name, Math.round(NEAR));
            paused = false;
            end("too_far", true);
            return;
        }
        detour(near);
        paused = false; resumes++;
        follower = new Follower(forwardRoute, reverse, near[0]);
        offLimit = Math.max(OFF_LIMIT, near[1] + 4);
        turningIn = true; plan = null; noWay = 0; waitMob = 0; waitLand = 0;
        banks = new Footing.Banks();
        anchorX = horse.getX(); anchorY = horse.getY(); anchorZ = horse.getZ(); anchorTick = ticks; anchorJumps = jumpsDone; coverHeld = false;
        yaw = horse.getYRot(); lastYaw = p.getYRot(); armed = true;
        int g = Gait.current(horse);
        origGear = gear = g;
        if (g > 0) wantGear = g;
        gearChangedAt = ticks - 100;
        Gait.clearCruise();
        stepUntilArc = -1; stepFromArc = -1;
        lastPacketNanos = System.nanoTime();
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.resumed", name));
        Routes.LOG.info("[forgeward_routes] carrying on: \"{}\" from {} along, {} off the line, {} ticks after the last key", name, Math.round(follower.arc), String.format("%.1f", near[1]), ticks - pauseKeyAt);
    }

    private static void dcap() {
        if (dn > 0 && Math.hypot(horse.getX() - dx_[dn - 1], horse.getZ() - dz_[dn - 1]) < 1) return;
        if (dn == dx_.length) { dx_ = Arrays.copyOf(dx_, dn * 2); dy_ = Arrays.copyOf(dy_, dn * 2); dz_ = Arrays.copyOf(dz_, dn * 2); }
        dx_[dn] = horse.getX(); dy_[dn] = horse.getY(); dz_[dn] = horse.getZ(); dn++;
    }

    /**
     * 1.3.0: the block a jump lands on, for J3's line. 1.2.5 named the column under the node centre, but the footing is the
     * highest floor anywhere under the footprint, so a face beside the centre read as minecraft:air. Looks across the footprint.
     */
    private static String faceName(Footing.Point jp) {
        int y = Mth.floor(jp.floor - 0.01);
        for (int x = Mth.floor(jp.x - fh.half); x <= Mth.floor(jp.x + fh.half); x++)
            for (int z = Mth.floor(jp.z - fh.half); z <= Mth.floor(jp.z + fh.half); z++) {
                String id = probe.id(x, y, z);
                if (!id.equals("minecraft:air") && !id.equals("minecraft:cave_air")) return id;
            }
        return "minecraft:air";
    }

    private static final double REJOIN_NEAR = 6, DETOUR_MIN = 8;
    private static final int STILL_TICKS = 20;

    /**
     * A detour counts when you left the line, kept moving, rejoined further on, and that stretch was quicker; stops and fights
     * don't count. Only a Wide route learns: Trail is locked until the map's lock comes. The server splices it in only if the
     * whole line comes out shorter, and keeps the line before it for one undo.
     */
    private static void detour(double[] near) {
        double rejoin = reverse ? forwardRoute.length - near[0] : near[0];
        double gained = rejoin - pauseLeaveArc, len = 0;
        for (int i = 1; i < dn; i++) len += Math.hypot(dx_[i] - dx_[i - 1], dz_[i] - dz_[i - 1]);
        int took = pauseMoving;   // ticks ridden: with the keys, and moving after them; the 2 s standing before it carries on don't count
        double expect = gained / Math.max(0.05, preSpeed);
        String no = RoutesClient.TEST && testOldDetour ? "learning from detours off"
                : item == null || !item.wide() || legs != null ? "not a Wide route"
                : cut ? "a free cut (the whole ride is learned at its end, if quicker)"
                : near[1] > REJOIN_NEAR ? "didn't rejoin the line (" + String.format("%.1f", near[1]) + " off)"
                : gained < DETOUR_MIN ? "rejoined " + Math.round(gained) + " further on, under " + Math.round(DETOUR_MIN)
                : detourHit ? "a fight" : detourStill > STILL_TICKS ? "stopped " + detourStill + " ticks"
                : dn < 2 ? "no line" : len >= gained - 1 ? "not shorter (" + Math.round(len) + " against " + Math.round(gained) + ")"
                : took >= expect ? "not quicker (" + took + " ticks, the line at this ride's pace " + Math.round(expect) + ")" : null;
        if (no != null) { lastDetour = "not learned: " + no; Routes.LOG.info("[forgeward_routes] detour: {}", lastDetour); return; }
        Route fr = forwardRoute;
        double leaveF = reverse ? fr.length - pauseLeaveArc : pauseLeaveArc, joinF = near[0];
        double a = Math.min(leaveF, joinF), b = Math.max(leaveF, joinF);
        List<double[]> pts = new ArrayList<>();
        List<Byte> fl = new ArrayList<>();
        for (int i = 0; i < fr.size(); i++) if (fr.s[i] < a) { pts.add(new double[] {fr.x[i], fr.y[i], fr.z[i]}); fl.add(fr.flags[i]); }
        for (int k = 0; k < dn; k++) { int i = reverse ? dn - 1 - k : k; pts.add(new double[] {dx_[i], dy_[i], dz_[i]}); fl.add((byte) 0); }
        for (int i = 0; i < fr.size(); i++) if (fr.s[i] > b) { pts.add(new double[] {fr.x[i], fr.y[i], fr.z[i]}); fl.add(fr.flags[i]); }
        int n = pts.size();
        double[] xs = new double[n], ys = new double[n], zs = new double[n];
        byte[] fs = new byte[n];
        for (int i = 0; i < n; i++) { xs[i] = pts.get(i)[0]; ys[i] = pts.get(i)[1]; zs[i] = pts.get(i)[2]; fs[i] = fl.get(i); }
        Route kept = new Route(xs, ys, zs, fs).simplified(0.35);
        Route sm = Footing.smooth(probe, fh, kept, 1.5);
        byte[] data = sm.encode();
        if (data.length > Route.MAX_BYTES) data = kept.encode();
        if (data.length > Route.MAX_BYTES || Route.decode(data) == null) { lastDetour = "not learned: line too big or bad"; Routes.LOG.info("[forgeward_routes] detour: {}", lastDetour); return; }
        if (RoutesClient.TEST && testNoLearn) { lastDetour = "not learned: the no-learn flag"; Routes.LOG.info("[forgeward_routes] detour: {}", lastDetour); return; }
        PacketDistributor.sendToServer(new Net.Learn(item.id, data, Net.DETOUR, reverse));
        lastDetour = "sent: " + Math.round(fr.length - sm.length) + " blocks shorter, the detour " + Math.round(len) + " for " + Math.round(gained) + " of line, " + took + " ticks";
        Routes.LOG.info("[forgeward_routes] detour: {}", lastDetour);
    }

    private static void stepAsk(Footing.Ask ask, double h2, double ahead) {
        ask.half = h2;
        ask.ahead = ahead;
        ask.holdOut = false;
        ask.back = Math.max(ask.back, 8);
        ask.maxNodes = Math.max(ask.maxNodes, h2 >= OPEN_HALF ? 16000 : 10000);
        if (h2 >= OPEN_HALF) ask.pull = Math.min(ask.pull, Footing.WIDE_PULL);
    }

    /**
     * One try per no-way spell: wider first, then wider and further, then over open land. A try that gets through is ridden until the horse is
     * past what stopped it; a try that doesn't starts another spell. False when the tries are spent: the caller stops and names it.
     */
    private static boolean stepOut(Footing.Plan np, double[][] mobs, double x, double y, double z, boolean water, Follower f) {
        if (stepFromArc < 0 || f.arc > stepFromArc + STEP_PROGRESS) { stepFromArc = f.arc; stepTries = 0; }
        if (stepTries >= STEP_TRIES) return false;
        int k = stepTries++;
        boolean open = k == STEP_TRIES - 1;
        Footing.Ask base = Footing.routeAsk(wide);
        double h2 = open ? OPEN_HALF : half + STEP_HALF_ADD[k], ah = open ? OPEN_AHEAD : base.ahead + STEP_AHEAD_ADD[k];
        Footing.Ask ask = Footing.routeAsk(wide);
        banks.apply(ask);
        ask.mobs = mobs;
        ask.side = planSide;
        stepAsk(ask, h2, ah);
        long t0 = System.nanoTime(), c0 = cpuNanos();
        Footing.Plan so = Footing.planBest(maker, f.route, fh, ask, x, y, z, water, f.arc);
        double ms = (System.nanoTime() - t0) / 1e6;
        plans++;
        planMsMax = Math.max(planMsMax, ms);
        planCpu(c0, ms);
        Routes.LOG.info("[forgeward_routes] step out {} of {} ({}): {} either side, {} ahead: {}, {} ms, nodes {}", k + 1, STEP_TRIES, open ? "open land" : "wider",
                Math.round(h2), Math.round(ah), so.status == Footing.GO ? "a way round, up to " + String.format("%.1f", maxOff(so)) + " off the line" : "no way (" + so.rule + ")", String.format("%.1f", ms), so.expanded);
        noWay = 0;
        if (so.status != Footing.GO) return true;
        plan = so; planSide = so.side; stepOuts++;
        stepHalf = h2; stepAhead = ah;
        stepUntilArc = Math.max(np.reachedArc, f.arc) + 8;
        offLimit = Math.max(offLimit, h2 + 4);
        planAt = ticks;
        HorsePlan.publish("route", horse, plan, "cruise");
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".replay.step_out"));
        return true;
    }

    /** (b): may a ride that would end now go on because the horse is swimming? Logs the first tick of each swim-out. */
    private static boolean swimOn(Follower f, String why) {
        if ((RoutesClient.TEST && testOldSwimEnd) || !horse.isInWater()) return false;
        if (swimTicks > SWIM_OUT_TICKS || f.off > SWIM_OUT_HALF) {
            Routes.LOG.info("[forgeward_routes] swim out: gave up after {} ticks in water, {} off the line ({})", swimTicks, String.format("%.1f", f.off), why);
            return false;
        }
        if (swimLoggedAt < 0 || swimTicks < swimLoggedAt) {
            swimOuts++;
            Routes.LOG.info("[forgeward_routes] swim out: {} while swimming, {} off the line at {} along: riding on for land (up to {} ticks, {} off)", why,
                    String.format("%.1f", f.off), Math.round(f.arc), SWIM_OUT_TICKS, Math.round(SWIM_OUT_HALF));
        }
        swimLoggedAt = swimTicks;
        return true;
    }

    private static double maxOff(Footing.Plan p) { double m = 0; for (Footing.Point q : p.pts) m = Math.max(m, q.off); return m; }

    /** Pressing on and going nowhere though the plan said go: the columns just ahead are in the way for this ride. False when the tries are spent. */
    private static boolean markStuck(Follower f, boolean wideMark) {
        if (stepFromArc < 0 || f.arc > stepFromArc + STEP_PROGRESS) { stepFromArc = f.arc; stepTries = 0; }
        if (stepTries >= STEP_TRIES) return false;
        stepTries++;
        float yr = horse.getYRot() * Mth.DEG_TO_RAD;
        double fx = -Mth.sin(yr), fz = Mth.cos(yr), hw = horse.getBbWidth() / 2;
        int marked = 0, markedUnder = 0;
        // 1.2.4: never a column under the horse's own box (Footing.stuckMarks says which are).
        List<int[]> cols = new ArrayList<>(Footing.stuckMarks(horse.getX(), horse.getZ(), fx, fz, hw));
        if (wideMark) {
            int hx = Mth.floor(horse.getX()), hz = Mth.floor(horse.getZ());
            int ux0 = Mth.floor(horse.getX() - hw), ux1 = Mth.floor(horse.getX() + hw), uz0 = Mth.floor(horse.getZ() - hw), uz1 = Mth.floor(horse.getZ() + hw);
            for (double ahead = hw + 0.5; ahead <= hw + 1.5; ahead += 1) for (double side = -hw - 3; side <= hw + 3.01; side += 0.5) {
                int bx = Mth.floor(horse.getX() + fx * ahead - fz * side), bz = Mth.floor(horse.getZ() + fz * ahead + fx * side);
                if (bx == hx && bz == hz) continue;
                boolean dup = false;
                for (int[] c : cols) if (c[0] == bx && c[1] == bz) { dup = true; break; }
                if (!dup) cols.add(new int[] {bx, bz, bx >= ux0 && bx <= ux1 && bz >= uz0 && bz <= uz1 ? 1 : 0});
            }
        }
        for (int[] c : cols) {
            if (c[2] == 1 && !Footing.testOldMarkUnder) { markedUnder++; continue; }
            maker.nogo(c[0], c[1]);
            marked++;
        }
        stuckMarks++;
        plan = null; noWay = 0;
        Routes.LOG.info("[forgeward_routes] stuck spot marked: {} columns ahead are in the way for this ride, {} under the horse left open{} ({} of {} tries); planning round them",
                marked, markedUnder, Footing.testOldMarkUnder ? " (old rule: marked)" : "", stepTries, STEP_TRIES);
        return true;
    }

    private static void stuckSpot(String what, Footing.Plan np) {
        String block = np.whatAt == null ? "nothing named" : (maker.marked(np.whatAt[0], np.whatAt[2]) ? "a stuck mark" : probe.id(np.whatAt[0], np.whatAt[1], np.whatAt[2])) + " at " + String.format("%+d", np.whatAt[1] - Mth.floor(horse.getY() + 0.01)) + " from the feet";
        Routes.LOG.info("[forgeward_routes] stuck-spot: {}: rule {}{}, {}, horse {} (feet {} into its block), {} corridor {} either side{}, reached {} of {} ahead, nodes {}, stuck marks {}",
                what, np.rule, Double.isNaN(np.ruleRise) ? "" : String.format(" (rise %+.2f)", np.ruleRise), block,
                horse.isInWater() ? "in water" : horse.onGround() ? "on the ground" : "off the ground", String.format("%.2f", horse.getY() - Mth.floor(horse.getY())),
                wide ? "Wide" : "Trail", Math.round(stepUntilArc > follower.arc ? stepHalf : half), stepUntilArc > follower.arc ? " (stepping out)" : "",
                Math.round(np.reachedArc - follower.arc), Math.round(Math.min(follower.route.length - follower.arc, wide ? 24 : 20)), np.expanded, maker.nogoCount());
    }

    /** Nothing inside the corridor gets through: stop and say what blocks it. */
    private static void endBlocked(Footing.Plan np) {
        String why = switch (np.whatState) {
            case Footing.TOO_HIGH -> "too high to jump";
            case Footing.DROP -> "a drop that would hurt";
            case Footing.HURTS -> "something that hurts";
            case Footing.BLOCKED -> "in the way";
            default -> "no footing";
        };
        Component named = null; String id = "nothing named";
        if (np.whatAt != null) { named = probe.name(np.whatAt[0], np.whatAt[1], np.whatAt[2]); String bid = probe.id(np.whatAt[0], np.whatAt[1], np.whatAt[2]); id = maker.marked(np.whatAt[0], np.whatAt[2]) ? "a stuck mark" : bid; sendMark(np.whatAt, bid, "no way through"); }
        lastRefusedAt = np.whatAt != null ? new double[] {np.whatAt[0] + 0.5, np.whatAt[2] + 0.5} : new double[] {horse.getX(), horse.getZ()};
        lastEndWhat = id + ", " + why + " (" + np.rule + "), step-out tries " + stepTries + ", got " + Math.round(np.reachedArc - follower.arc) + " of " + Math.round(Math.min(follower.route.length - follower.arc, wide ? 24 : 20)) + " ahead";
        Routes.LOG.info("[forgeward_routes] no way through inside the {} corridor: {}; this horse clears {}, nodes {}", wide ? "Wide" : "Trail", lastEndWhat, String.format("%.1f", fh.clear), np.expanded);
        endKey = "blocked_by";
        endArgs = new Object[] {named == null ? Component.literal("?") : named, Component.translatable(Routes.MOD_ID + ".why." + (np.whatState == Footing.TOO_HIGH ? "high" : np.whatState == Footing.DROP ? "drop" : np.whatState == Footing.HURTS ? "hurts" : "way"))};
        end("blocked", false);
    }

    /** Ends naming the entity by its type (never a player's name) and its distance from the horse. */
    private static void endOn(String why, Entity e) {
        double d = Math.hypot(e.getX() - horse.getX(), e.getZ() - horse.getZ());
        lastEndWhat = e.getType().getDescriptionId() + " " + String.format("%.1f", d) + " from the horse" + ("in_the_way".equals(why) ? ", waited " + waitMob + " ticks" : "");
        Routes.LOG.info("[forgeward_routes] {}: {}", "hostile".equals(why) ? "hostile on the line, no way round" : "in the way", lastEndWhat);
        endArgs = new Object[] {e.getType().getDescription(), Math.round(d)};
        end(why, false);
    }

    /** handleDamageEvent has just set this from the server's packet, cause included. No source at all is taken as an attack. */
    /** Attacked means by something other than the horse or itself; no source at all counts as an attack. Shared with auto-ride. */
    static boolean attackSource(LivingEntity who, Entity mount) {
        DamageSource s = who.getLastDamageSource();
        Entity by = s == null ? null : s.getEntity(), direct = s == null ? null : s.getDirectEntity();
        return s == null || (by != null && by != mount && by != who) || (direct != null && direct != mount && direct != who);
    }

    private static boolean attacked(LivingEntity who, String which) {
        DamageSource s = who.getLastDamageSource();
        Entity by = s == null ? null : s.getEntity(), direct = s == null ? null : s.getDirectEntity();
        boolean attack = attackSource(who, horse);
        if (!attack) otherDamage++;
        // Say where the horse was against its plan.
        String where = "";
        if (horse != null && follower != null && maker != null && fh != null) {
            double[] w = plan == null ? null : plan.where(horse.getX(), horse.getZ());
            int st = (int) maker.node(fh, follower.route, horse.getX(), horse.getZ(), follower.arc)[0];
            where = String.format(", %s, the planner reads where it stands: %s", w == null ? "no plan" : String.format("%.1f off its plan", Math.abs(w[1])), Footing.stateName(st));
            // 1.3.0 cover: what's at the rider's eyes, and how high they are against the room the planner asks for (horse + RIDER), so the
            // next run says whether RIDER is short for this horse or the horse strayed under it.
            if (s != null && "inWall".equals(s.type().msgId()) && probe != null)
                where += String.format(", at the eyes %s, eyes %.2f above the hooves against %.2f planned room", probe.id(Mth.floor(who.getX()), Mth.floor(who.getEyeY()), Mth.floor(who.getZ())),
                        who.getEyeY() - horse.getY(), fh.body);
        }
        Routes.LOG.info("[forgeward_routes] hit: {} hurt by {}, from {}, direct {}, health {}, {}" + where, which, s == null ? "no source" : s.type().msgId(),
                by == null ? "nothing" : by.getType().getDescriptionId(), direct == null ? "nothing" : direct.getType().getDescriptionId(), String.format("%.1f", who.getHealth()), attack ? "an attack: riding on, clear of hostiles" : "not an attack: riding on");
        return attack;
    }

    static double toSegment(double x, double z, double[] a, double[] b) {
        double dx = b[0] - a[0], dz = b[2] - a[2], l2 = dx * dx + dz * dz;
        double t = l2 < 1e-9 ? 0 : Mth.clamp(((x - a[0]) * dx + (z - a[2]) * dz) / l2, 0, 1);
        return Math.hypot(x - (a[0] + dx * t), z - (a[2] + dz * t));
    }

    /** What the horse was doing at its worst off the line, in words: no position. */
    private static String doing(Follower f) {
        String where = horse.isInWater() ? "swimming" : !horse.onGround() ? "in the air" : "on the ground";
        double[] p = f.route.at(f.arc), q = f.route.at(f.arc + 4), s = f.route.at(f.arc + 8);   // the travelled line: arc grows either way
        float bend = Math.abs(Mth.wrapDegrees((float) (Mth.atan2(s[2] - q[2], s[0] - q[0]) - Mth.atan2(q[2] - p[2], q[0] - p[0])) * Mth.RAD_TO_DEG));
        return where + ", the line bending " + Math.round(bend) + " degrees over the next 8, " + (forward ? "going" : "holding") + (flying ? ", jumping" : "") + (plan == null ? ", no plan" : "");
    }

    /** What's in front of a stuck horse, by name and height above its feet, and its size: no position. */
    private static String inTheWay(Minecraft mc) {
        float yr = horse.getYRot() * Mth.DEG_TO_RAD;
        double fx = -Mth.sin(yr), fz = Mth.cos(yr), hw = horse.getBbWidth() / 2 + 0.4;
        int feet = Mth.floor(horse.getY() + 0.01);
        StringBuilder b = new StringBuilder();
        net.minecraft.core.BlockPos.MutableBlockPos m = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int out = 0; out <= 1; out++) for (double side : new double[] {-1, 0, 1}) {
            double x = horse.getX() + fx * (hw + out) - fz * side * (hw - 0.4), z = horse.getZ() + fz * (hw + out) + fx * side * (hw - 0.4);
            for (int h = 0; h <= 3; h++) {
                m.set(Mth.floor(x), feet + h, Mth.floor(z));
                var s = mc.level.getBlockState(m);
                if (s.getCollisionShape(mc.level, m).isEmpty()) continue;
                b.append(b.length() == 0 ? "" : ", ").append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock())).append(" at +").append(h)
                        .append(side == 0 ? " ahead" : side < 0 ? " ahead left" : " ahead right").append(out == 0 ? "" : ", a block on");
            }
        }
        if (b.length() == 0) b.append("nothing solid within 2 ahead");
        int nj = plan == null ? -1 : plan.nextJump(plan.where(horse.getX(), horse.getZ())[0]);
        return b + "; horse " + horse.getType().getDescriptionId() + " " + String.format("%.2f x %.2f", horse.getBbWidth(), horse.getBbHeight()) + ", "
                + (horse.isInWater() ? "in water" : horse.onGround() ? "on the ground" : "off the ground") + ", clears " + String.format("%.1f", fh.clear) + ", jumps " + jumpsDone
                + ", plan " + (plan == null ? "none" : "next jump " + (nj < 0 ? "none" : String.format("%.1f on, rise %.1f", plan.pts.get(nj).along - plan.where(horse.getX(), horse.getZ())[0], plan.pts.get(nj).rise)));
    }

    /** The last word on this tick's input: after Icy's gait and Shoulder Surfing's rotation of the keys. */
    static void input(Input in) {
        if (!active || paused) return;
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;
        in.up = forward; in.down = false; in.left = false; in.right = false;
        in.forwardImpulse = forward ? 1F : 0F;
        in.leftImpulse = 0F;
        in.jumping = charging;
        if (RoutesClient.TEST && testOldMouse) {
            if (freeLook) { horse.setYRot(yaw); lastYaw = p.getYRot(); }
            else { p.setYRot(yaw); lastYaw = yaw; }
            return;
        }
        // The horse's heading goes on in HorseSteerMixin; this is only where the rider looks.
        if (freeLook || lookHold > 0) {
            if (!freeLook) lookHold--;
            easing = true;
        } else if (easing) {
            float d = Mth.wrapDegrees(yaw - p.getYRot());
            if (Math.abs(d) <= LOOK_EASE) { p.setYRot(yaw); easing = false; }
            else p.setYRot(p.getYRot() + Mth.clamp(d, -LOOK_EASE, LOOK_EASE));
        } else p.setYRot(yaw);
        lastYaw = p.getYRot();
    }

    /** For HorseSteerMixin: the heading to put on this horse this tick, or NaN when no ride steers it. */
    public static float headingFor(AbstractHorse h) {
        return active && !paused && h == horse && !(RoutesClient.TEST && testOldMouse) ? yaw : Float.NaN;
    }

    // ---- the ride, for learning ----
    /**
     * 1.3.5 (ride back out): this ride's own tracks back from where the horse is, at least minLen long and out to where they are clear (or
     * more) from the refused spot, at most maxLen; null when the ride has fewer than 3 blocks of tracks. Only between a ride's end and the next start.
     */
    static Route tracksBack(double minLen, double[] awayFrom, double clear, double maxLen) {
        java.util.List<double[]> path = new java.util.ArrayList<>();
        tracksInto(path);
        return backAlong(path, minLen, awayFrom, clear, maxLen, null);
    }

    /** 1.3.6: this ride's tracks, appended to a path (RideTo keeps the whole go's). Only between a ride's end and the next start. */
    static void tracksInto(java.util.List<double[]> path) {
        for (int i = 0; i < rn; i++) {
            if (!path.isEmpty()) { double[] l = path.get(path.size() - 1); if (Math.hypot(rx[i] - l[0], rz[i] - l[2]) < 0.5) continue; }
            path.add(new double[] {rx[i], ry[i], rz[i]});
        }
    }

    /** A path's tail turned round: from its last point back, at least minLen and out to clear from awayFrom, at most maxLen; null under 3
     *  blocks. cut[0], when given, gets the index of the path point the route ends at. */
    static Route backAlong(java.util.List<double[]> path, double minLen, double[] awayFrom, double clear, double maxLen, int[] cut) {
        int n = path.size();
        if (n < 2) return null;
        java.util.List<double[]> pts = new java.util.ArrayList<>();
        double len = 0; int end = n - 1;
        pts.add(path.get(n - 1));
        for (int i = n - 2; i >= 0; i--) {
            double[] a = pts.get(pts.size() - 1), p = path.get(i);
            len += Math.hypot(p[0] - a[0], p[2] - a[2]);
            pts.add(p); end = i;
            boolean far = awayFrom == null || Math.hypot(p[0] - awayFrom[0], p[2] - awayFrom[1]) >= clear;
            if (len >= maxLen || len >= minLen && far) break;
        }
        if (cut != null) cut[0] = end;
        if (len < 3 || pts.size() < 2) return null;
        double[] x = new double[pts.size()], y = new double[pts.size()], z = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) { x[i] = pts.get(i)[0]; y[i] = pts.get(i)[1]; z[i] = pts.get(i)[2]; }
        return new Route(x, y, z, new byte[pts.size()]);
    }

    private static void capture(AbstractHorse h, int flags) {
        double step = rn == 0 ? 99 : Math.hypot(h.getX() - rx[rn - 1], h.getZ() - rz[rn - 1]);
        if (step < 1 && (flags & (Route.F_JUMP | Route.F_LAND)) == 0) return;
        if (rn == rx.length) { rx = Arrays.copyOf(rx, rn * 2); ry = Arrays.copyOf(ry, rn * 2); rz = Arrays.copyOf(rz, rn * 2); rf = Arrays.copyOf(rf, rn * 2); }
        rx[rn] = h.getX(); ry[rn] = h.getY(); rz[rn] = h.getZ(); rf[rn] = (byte) flags; rn++;
        rideFlags = 0;
    }

    /** A Wide route ridden whole, clean and quicker: send the line the horse took. The server keeps the recording for "go back". */
    private static void learn() {
        lastLearnSent = false;
        if (item == null || !item.wide() || legs != null) return;
        // A paused ride's line is partly the rider's own steering: its detours learn on their own, not as a whole ride.
        String no = startArc > 2 || cut && cutPart ? "joined part way" : pauses > 0 ? "paused (its detours learn on their own)" : snapBacks > 0 ? "snap-backs" : quietHolds > 0 ? "server stalls" : landWaits > 0 ? "waited for land" : mobWaits > 0 ? "waited for a mob" : rn < 2 ? "no line" : null;
        int best = reverse ? item.bestR : item.bestF;
        if (best <= 0) best = item.recTicks;
        if (no == null && best > 0 && ticks >= best) no = "not quicker (" + ticks + " ticks, best " + best + ")";
        if (no == null && RoutesClient.TEST && testNoLearn) no = "the no-learn flag";
        if (no != null) { Routes.LOG.info("[forgeward_routes] learn: not this ride, {}", no); return; }
        Route raw = new Route(Arrays.copyOf(rx, rn), Arrays.copyOf(ry, rn), Arrays.copyOf(rz, rn), Arrays.copyOf(rf, rn));
        if (reverse) {
            // Stored forward: a ride to the start runs backward. Its jumps and landings only mean anything the way they were ridden, so they go (the planner reads the ground anyway).
            raw = raw.reversed();
            for (int i = 0; i < raw.size(); i++) raw.flags[i] &= Route.F_WATER;
        }
        Route kept = raw.simplified(0.35);
        Route sm = Footing.smooth(probe, fh, kept, 1.5);
        byte[] data = sm.encode();
        if (data.length > Route.MAX_BYTES) data = kept.encode();
        if (data.length > Route.MAX_BYTES) { Routes.LOG.info("[forgeward_routes] learn: line too big ({} bytes)", data.length); return; }
        PacketDistributor.sendToServer(new Net.Learn(item.id, data, ticks, reverse));
        lastLearnSent = true;
        Routes.LOG.info("[forgeward_routes] learn: sent \"{}\" {}, {} ticks (best {}), {} points, {} blocks", name, reverse ? "to start" : "to end", ticks, best, sm.size(), Math.round(sm.length));
    }

    /** keepGait: the rider took over, so their own gait carries on. Otherwise the horse halts. */
    public static void end(String why, boolean keepGait) {
        if (!active) return;
        active = false;
        lastEnd = why;
        Follower f = follower;
        if (horse != null && horse.isAlive()) {
            int to = keepGait ? origGear : 0;
            if (to != gear) gear = Gait.set(horse, gear, to);
        }
        lastStopsMade = stopsMade; lastStopHeldMax = stopHeldMax; lastLegSwitches = legSwitches; lastTrailBendPlans = trailBendPlans;
        lastFallsPast6 = fallsPast6; lastEarlyLeaves = earlyLeaves; lastHopSpeedMax = hopSpeedMax; lastTopErrMax = topErrMax; lastDelayedHeld = delayedHeld; lastOverhangPicks = Footing.OVERHANG_PICKS.get() - overhangAt;
        lastJumpsObstacle = jumpsObstacle; lastJumpsHop = jumpsHop; lastDetours = detours; lastPlans = plans; lastNoWay = noWays; lastPlanMsMax = planMsMax; double[] cpuSt = planCpuStats(); lastPlanCpuP95 = cpuSt[0]; lastPlanCpuMax = cpuSt[1]; lastPlanWallP95 = cpuSt[2]; lastWorstOff = worstOff; lastTicks = ticks; lastMobWaits = mobWaits;
        lastAttacks = attacks; lastOtherDamage = otherDamage; lastHostilesKeptClear = seen.count(); lastHostileNearest = seen.gap();
        lastMouseLooks = mouseLooks; lastAirTicks = airTicks;
        lastPauses = pauses; lastResumes = resumes; lastStepOuts = stepOuts; lastStepTries = stepTries; lastStuckMarks = stuckMarks; lastMarksLifted = marksLifted; lastLateHops = lateHops; lastSwimOuts = swimOuts; lastSwimLongest = swimLongest;
        lastStartEscapes = startEscapes; lastThinEscapes = thinEscapes; lastCoverEscapes = coverEscapes; lastHarmEscapes = harmEscapes; lastJumpsLost = jumpsLost; lastLateJumps = lateJumps; lastDelayedHops = delayedHops;
        if (lateJumps + jumpsLost + delayedHops > 0 || takeOffs != landings) Routes.LOG.info("[forgeward_routes] jumps this ride: {} late faces eased off for{}, {} lost, {} delayed hops (off the ground before the release, fired on landing), take-offs {}, landings {}{}{}", lateJumps,
                RoutesClient.TEST && testOldLateJump ? " (old rule: charged at them)" : "", jumpsLost, delayedHops, takeOffs, landings,
                RoutesClient.TEST && testOldLandTrigger ? ", old rule: a charge on the landing tick" : "", RoutesClient.TEST && testOldEarlyRelease ? ", old rule: let go a tick early" : "");
        if (jumpsDone > 0) Routes.LOG.info("[forgeward_routes] jump charges this ride: {} of {} jumps sized below the full charge{}", jumpsSized, jumpsDone, RoutesClient.TEST && testOldFullCharge ? " (old rule: always full)" : "");
        if (startEscapes > 0) Routes.LOG.info("[forgeward_routes] start cell: planned out from under room overhead {} times this ride", startEscapes);
        if (thinEscapes > 0) Routes.LOG.info("[forgeward_routes] start cell: planned out past a narrow solid {} times this ride", thinEscapes);
        if (coverEscapes > 0) Routes.LOG.info("[forgeward_routes] start cell: planned out from under cover {} times this ride", coverEscapes);
        if (harmEscapes > 0) Routes.LOG.info("[forgeward_routes] start cell: planned out of something that hurts {} times this ride", harmEscapes);
        if (marksLifted > 0) Routes.LOG.info("[forgeward_routes] stuck marks: {} lifted from under the horse this ride", marksLifted);
        lastStaleReleases = staleReleases; lastLateHopsHeld = lateHopsHeld; lastEdgeReleases = edgeReleases; lastSwimBlocksLongest = swimBlocksLongest;
        lastBankArms = banks.stalls; lastBankExpiries = banks.expiries; lastBankDryStalls = banks.dryStalls;
        if (staleReleases + lateHopsHeld + edgeReleases + banks.stalls + banks.dryStalls > 0)
            Routes.LOG.info("[forgeward_routes] 1.3.8 this ride: stale releases dropped {}, hops not fired from under their take-off {}, hops let go at the take-off point {}; the swim give-up armed {} (expired unswum {}), land stalls with no water ahead {}; longest swim {} blocks",
                    staleReleases, lateHopsHeld, edgeReleases, banks.stalls, banks.expiries, banks.dryStalls, String.format("%.1f", swimBlocksLongest));
        paused = false;
        lastReachFar = reachFar; lastReachLimMin = reachLimMin > 1e8 ? -1 : reachLimMin; lastReachLimMax = reachLimMax; lastReachWhy = reachWhy; lastReachWhyLast = reachWhyLast;
        if (reachWhy != null) Routes.LOG.info("[forgeward_routes] plans' reach, why the furthest plan stopped short: {}", reachWhy);
        if (reachWhyLast != null && !reachWhyLast.equals(reachWhy)) Routes.LOG.info("[forgeward_routes] plans' reach, why the last plan stopped short: {}", reachWhyLast);
        Routes.LOG.info("[forgeward_routes] plans' reach this ride: furthest planned point {} off the line, allowed {} to {} (width {}, stray {})", String.format("%.1f", reachFar), String.format("%.2f", lastReachLimMin), String.format("%.2f", reachLimMax), String.format("%.1f", half), String.format("%.1f", reachStray));
        reachFar = 0; reachLimMin = 1e9; reachLimMax = 0; reachWhy = null; reachWhyLast = null;
        Routes.LOG.info("[forgeward_routes] replay end ({}): \"{}\" {}, {} -> {} of {} blocks, moved {}, {} ticks, worst off line {} at {} along ({}); {} corridor, full speed {}; plans {} (slowest {} ms, p95 {} ms, CPU p95 {} ms, CPU max {} ms, most nodes {}), no-way spells {}, detours {}; jumps {} (obstacle {}, gap {}; recorded {}), quiet holds {} ({} ticks), land waits {}, mob waits {}, snap-backs {}, slowed {}, attacks ridden through {}, other damage {}, hostiles kept clear of {} (nearest gap {}), mouse moved on {} ticks, in the air unplanned {} ticks",
                why, name, reverse ? "to start" : "to end", Math.round(startArc), Math.round(f.arc), Math.round(f.route.length), Math.round(moved), ticks,
                String.format("%.1f", worstOff), Math.round(worstOffArc), worstOffWhat, corridorWords(), fullSpeed ? "on" : "off", plans, String.format("%.1f", planMsMax), String.format("%.1f", lastPlanWallP95), String.format("%.1f", lastPlanCpuP95), String.format("%.1f", lastPlanCpuMax), nodesMax, noWays, detours,
                jumpsDone, jumpsObstacle, jumpsHop, f.jumpsPlanned(), quietHolds, quietTicks, landWaits, mobWaits, snapBacks, slowed, attacks, otherDamage, seen.count(), seen.gap() < 0 ? "none" : String.format("%.1f", seen.gap()), mouseLooks, airTicks);
        // 1.3.0: what planning cost the main thread this ride (the block copy and the hand-off), and where the plans ran.
        if (mainN > 0) { float[] mm = java.util.Arrays.copyOf(mainMs, mainN); java.util.Arrays.sort(mm); lastMainP95 = mm[Math.max(0, (int) Math.ceil(mainN * 0.95) - 1)]; lastMainMax = mm[mainN - 1]; }
        else { lastMainP95 = -1; lastMainMax = -1; }
        if (mainN > 0 && CPU_ON) { float[] mc2 = java.util.Arrays.copyOf(mainCpuMs, mainN); java.util.Arrays.sort(mc2); lastMainCpuP95 = mc2[Math.max(0, (int) Math.ceil(mainN * 0.95) - 1)]; lastMainCpuMax = mc2[mainN - 1]; }
        else { lastMainCpuP95 = -1; lastMainCpuMax = -1; }
        Routes.LOG.info("[forgeward_routes] planning this ride: {}, rounds {} applied, {} stale dropped; main thread per round p95 {} ms, max {} ms (block copy max {} ms, {} sections a round); main thread CPU per round p95 {} ms, max {} ms; the slowest round: {}",
                RoutesClient.TEST && testOldSyncPlan ? "on the main thread (old rule)" : "on the planner thread", appliedPlans, staleDropped, String.format("%.1f", lastMainP95), String.format("%.1f", lastMainMax),
                String.format("%.1f", copyMsMax), mainN == 0 ? 0 : sectionsSum / mainN, String.format("%.1f", lastMainCpuP95), String.format("%.1f", lastMainCpuMax), worstParts);
        Routes.LOG.info("[forgeward_routes] overhang floors this ride: {} column reads chose a floor under an overhang", lastOverhangPicks);
        rideSeq++; job = null;
        if ("arrived".equals(why)) learn(); else lastLearnSent = false;
        // 1.3.0 2E: a point-to-point ride that met a dead end backs out and asks for the way again from here (RideTo, up to 3 times).
        boolean now = RoutesClient.TEST && testOldEndExecute;
        // 1.4.14: with a stop still ahead, it rides on to that stop instead, waits there, and goes on along the route from it.
        if (cut && "blocked".equals(why)) {
            final String nm = name, rid = routeId; final Route fr = forwardRoute; final boolean rev = reverse;
            final double[] stop = rideStops != null && stopIdx < rideStops.length ? f.route.at(rideStops[stopIdx][0]) : null;
            RideTo.pending = true; Minecraft.getInstance().tell(() -> FreeCut.blocked(rid, nm, fr, rev, stop));
        }
        if (RideTo.P2P_ID.equals(routeId) && "blocked".equals(why)) { if (now) Minecraft.getInstance().execute(RideTo::blocked); else { RideTo.pending = true; Minecraft.getInstance().tell(RideTo::blocked); } }
        // 1.3.5: the ride back out ended: ask again from here (arrived or blocked), or stop (the rider took over).
        if (RideTo.BACK_ID.equals(routeId)) { RideTo.lastBackTicks = ticks; final String w = why; if (now) Minecraft.getInstance().execute(() -> RideTo.backEnded(w)); else { RideTo.pending = true; Minecraft.getInstance().tell(() -> RideTo.backEnded(w)); } }
        // The ride's own end line ("Arrived", "Home") waits for the posts' answer (HitchArrive.hold): said only if the ride stays
        // mounted, so a ride that walks on to a post shows the post's tie line alone.
        boolean hitchLeg = HitchArrive.HITCH_ID.equals(routeId), held = false;
        boolean resumeLeg = RideTo.P2P_ID.equals(routeId) && "arrived".equals(why) && RideTo.resume != null;
        if (hitchLeg) { final String w = why; HitchArrive.pending = true; Minecraft.getInstance().tell(() -> HitchArrive.legEnded(w)); }
        // 1.4.14: the ride on to a stop after a blocked cut arrived: no post, no "Arrived"; the route goes on from the stop (FreeCut.resumeAt).
        else if (resumeLeg) { held = true; RideTo.pending = true; Minecraft.getInstance().tell(RideTo::resumed); }
        // 1.4.9: a saved route set to something other than the post (ArriveChoice): mounted says the end line and stays; off, off_stay and
        // back say it, then act (queued like the hand-offs above). The route's option wins over a post near its end.
        else if ("arrived".equals(why) && !Net.ARRIVE_POST.equals(arrive) && horse != null) {
            if (!Net.ARRIVE_MOUNTED.equals(arrive)) { final String a = arrive, rid = routeId, nm = name; final boolean rev = reverse; Minecraft.getInstance().tell(() -> ArriveChoice.arrived(a, rid, nm, rev)); }
        }
        else if (("arrived".equals(why) || "home".equals(why)) && !RideTo.BACK_ID.equals(routeId) && horse != null) {
            final double hx = horse.getX(), hy = horse.getY(), hz = horse.getZ();
            held = HitchArrive.hold("home".equals(why) ? Component.translatable(Routes.MOD_ID + ".end.home") : Component.translatable(Routes.MOD_ID + ".end.arrived", name));
            final int seq = rideSeq; HitchArrive.pending = true; Minecraft.getInstance().tell(() -> HitchArrive.arrived(hx, hy, hz, seq));
        }
        if (!held && !"left".equals(why) && !(hitchLeg && ("arrived".equals(why) || HitchArrive.CANT_REACH.contains(why)))) {
            String key = endKey != null ? endKey : why;
            if ("arrived".equals(why)) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".end.arrived", name));
            else if ("home".equals(why)) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".end.home"));
            else RoutesClient.say(endArgs != null ? Component.translatable(Routes.MOD_ID + ".end." + key, endArgs) : Component.translatable(Routes.MOD_ID + ".end." + key));
        }
        HorsePlan.publish("route", horse, null, "off");
        horse = null;
        plan = null;
        endArgs = null;
        endKey = null;
    }
}
