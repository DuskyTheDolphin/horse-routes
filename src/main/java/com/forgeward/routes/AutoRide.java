package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * The rider picks a gait with Icy's gears and presses the key; the horse keeps going along the rider's heading and handles the
 * footing. A/D and the mouse steer the heading without turning it off; S, jump or the key again turn it off. No second planner:
 * every few ticks this builds a straight line from the horse along the heading (its heights traced off the ground, so a hillside
 * isn't read as a wall) and hands it to Routes v2's Footing.plan as the corridor, lane_half either side. So the jumps, the drop
 * rule, going round trees, fences and passive mobs, the harm margin and the river lean are the same code and the same rules as a
 * route. The client steers, as in Replay: the rider's yaw and the movement keys' result at MovementInputUpdateEvent LOWEST.
 * Nothing here loads a chunk or asks the server for anything. Stops are approached: the horse slows and halts at the edge, then
 * says why.
 */
public final class AutoRide {
    private AutoRide() {}

    private static final int PLAN_EVERY = 4, NO_WAY_TICKS = 20, CHARGE = 11, STUCK_TICKS = 80, GEAR_READ_EVERY = 5;
    private static final double JUMP_NEAR = 12;
    private static final float YAW_RATE = 14, YAW_RATE_AIR = 6;
    private static final double[] FRAC = {0, 0.2, 0.45, 0.7, 1.0};   // Icy's BhGears: each gear's share of the horse's own speed
    private static final double[] LAND_AHEAD = {8, 16};

    public static boolean testNoQuietHold;
    public static String lastEnd = "", lastEndWhat = "";
    public static int lastJumps, lastDetours, lastPlans, lastTicks, lastQuietHolds, lastSnapBacks, lastOtherDamage, lastMobWaits, lastWalkTicks, lastLowestGear, lastAttacks, lastHostilesKeptClear, lastChargePlans;
    public static double lastMoved, lastPlanMsMax, lastCourseTurned, lastWorstOff, lastHostileNearest;
    public static long hudDrawn() { return AutoRideHud.drawn; }
    public static String lastRefusal = "";

    private static boolean active;
    private static AbstractHorse horse;
    private static Footing.Horse fh;
    private static Footing.Maker maker;
    private static ClientProbe probe;
    private static Footing.Plan plan;
    private static Footing.Plan lastSaid;
    private static float course, course0, yaw, lastYaw, turnSincePlan;
    private static double laneX, laneZ;
    private static boolean forward, charging, armed, freeLook, wasQuiet, flying, airborne;
    private static int awaitTicks;
    private static int chargeLeft, chargeHeld;
    private static double prevX, prevZ, anchorX, anchorY, anchorZ, speed, topEst, drift, moved, planMsMax, worstOff;
    private static int ticks, planAt, noWay, waitMob, mobSince, anchorTick, hurtP, hurtH, gearChangedAt, snapUntil, gearReadAt;
    private static int jumps, detours, plans, quietHolds, snapBacks, otherDamage, mobWaits, walkTicks, lowestGear, lastDetourAt, attacks, chargePlans, airTicks;
    private static final MobCircles.Seen seen = new MobCircles.Seen();
    private static int gear, wantGear, lastRead = -1;
    // A stop ahead: where along the plan to halt, and why. NaN = none.
    private static double haltAlong = Double.NaN;
    private static String haltKey, haltWhat;
    private static Object[] haltArgs;
    private static boolean landSlow;
    private static Object[] endArgs;
    private static String endKey;

    public static boolean active() { return active; }
    public static int gear() { return gear; }
    public static float course() { return course; }
    /** What the HUD tag says after "Auto-ride": the gait, or why it's holding or slowing. */
    public static String state() {
        if (!active) return "";
        if (!forward) return waitMob > 0 ? "holding" : wasQuiet ? "waiting on the server" : "holding";
        if (!Double.isNaN(haltAlong)) return "stopping";
        if (landSlow) return "slowing";
        return gear <= 1 ? "walk" : gear == 2 ? "trot" : gear == 3 ? "canter" : "gallop";
    }

    /** The key: on when off, off when on. */
    static void pressed(Minecraft mc) {
        if (active) { end("key", true); return; }
        start(mc);
    }

    public static boolean start(Minecraft mc) {
        LocalPlayer p = mc.player;
        lastRefusal = "";
        if (p == null || !(p.getControlledVehicle() instanceof AbstractHorse h) || !h.isSaddled() || h.getControllingPassenger() != p) return refuse("ride_first");
        int g = Gait.read(h);
        int min = RoutesClient.AUTO_MIN_GEAR.get();
        if (RoutesClient.ICY && g < min) return refuse("gear_first", min);
        // Only one drives: a route being followed stops here.
        if (Replay.active()) Replay.end("user", true);
        horse = h;
        fh = ClientProbe.horse(h);
        fh.safeDrop = Math.min(fh.safeDrop, RoutesClient.AUTO_MAX_DROP.get());
        probe = new ClientProbe(mc.level);
        maker = new Footing.Maker(probe);
        plan = null; lastSaid = null;
        course = course0 = p.getYRot();
        yaw = lastYaw = p.getYRot();
        laneX = h.getX(); laneZ = h.getZ();
        forward = true; charging = false; armed = false; freeLook = false; wasQuiet = false; flying = false; airborne = false;
        chargeLeft = chargeHeld = 0;
        prevX = anchorX = h.getX(); prevZ = anchorZ = h.getZ(); anchorY = h.getY();
        speed = 0.2; topEst = 0.43; drift = 0; moved = 0; planMsMax = 0; worstOff = 0;
        ticks = noWay = waitMob = anchorTick = 0; planAt = -100; snapUntil = -1; gearReadAt = 0; lastDetourAt = -1000;
        jumps = detours = plans = quietHolds = snapBacks = otherDamage = mobWaits = walkTicks = attacks = chargePlans = airTicks = planSide = sideSwitches = 0;
        seen.clear();
        hurtP = p.hurtTime; hurtH = h.hurtTime;
        gear = wantGear = RoutesClient.ICY ? g : Follower.CANTER;
        lowestGear = gear;
        lastRead = gear;
        gearChangedAt = -100;
        haltAlong = Double.NaN; haltKey = null; haltWhat = null; haltArgs = null; landSlow = false;
        endArgs = null; endKey = null; lastEnd = ""; lastEndWhat = "";
        Gait.clearCruise();
        Replay.lastPacketNanos = System.nanoTime();
        active = true;
        Routes.LOG.info("[forgeward_routes] auto-ride start: gear {}, lane {} either side, plans {} ahead, horse clears {} (step {}, safe drop {}), mouse steers {}, Shoulder Surfing decoupled {}",
                gear, RoutesClient.AUTO_LANE.get(), RoutesClient.AUTO_AHEAD.get(), String.format("%.1f", fh.clear), String.format("%.1f", fh.step), String.format("%.1f", fh.safeDrop),
                RoutesClient.AUTO_MOUSE.get(), RoutesClient.SS && SsLink.decoupled());
        return true;
    }

    private static boolean refuse(String key, Object... args) {
        lastRefusal = key;
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".auto.refused." + key, args));
        Routes.LOG.info("[forgeward_routes] auto-ride refused: {}", key);
        return false;
    }

    /** Every client tick, before the horse and the rider move. */
    static void pre(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (p == null) { end("left", true); return; }
        if (p.getControlledVehicle() != horse || !horse.isAlive()) { end("dismounted", false); return; }
        ticks++;

        // ---- taking over: S or jump turn it off; keys held from before the start count once they've been let go ----
        boolean off = mc.options.keyDown.isDown() || mc.options.keyJump.isDown();
        if (off && armed) { end("steered", true); return; }
        if (!off) armed = true;

        // ---- the heading: A/D turn it, the mouse turns it where the mouse moves the rider's yaw ----
        freeLook = RoutesClient.ICY && Gait.freeLookHeld();
        boolean decoupled = RoutesClient.SS && SsLink.decoupled();
        float turn = 0;
        float rate = RoutesClient.AUTO_STEER_RATE.get().floatValue();
        if (mc.options.keyLeft.isDown()) turn -= rate;
        if (mc.options.keyRight.isDown()) turn += rate;
        if (!freeLook && !decoupled && RoutesClient.AUTO_MOUSE.get()) {
            float d = Mth.wrapDegrees(p.getYRot() - lastYaw);
            if (Math.abs(d) > 0.05F) turn += d;
        }
        if (turn != 0) {
            course = Mth.wrapDegrees(course + turn);
            turnSincePlan += Math.abs(turn);
            laneX = horse.getX(); laneZ = horse.getZ();
            // A real turn plans again now; a twitch of the mouse waits for the next plan.
            if (turnSincePlan > 3) plan = null;
        }

        boolean riderHit = p.hurtTime > hurtP, horseHit = horse.hurtTime > hurtH;
        hurtP = p.hurtTime; hurtH = horse.hurtTime;
        if (riderHit || horseHit) {
            boolean attack = (riderHit && Replay.attackSource(p, horse)) || (horseHit && Replay.attackSource(horse, horse));
            Routes.LOG.info("[forgeward_routes] auto-ride hurt: {}{}, {}", riderHit ? "rider" : "", horseHit ? (riderHit ? " and horse" : "horse") : "", attack ? "an attack: riding on, clear of hostiles" : "not an attack");
            if (attack) { attacks++; plan = null; }
            else otherDamage++;
            if (RoutesClient.STOP_ANY_HURT.get()) { end("hurt", false); return; }
        }

        // ---- the rider's gait: a shift with Icy's keys becomes the cruise gait; gear 0 turns it off ----
        // Two reads 5 ticks apart must agree, and none within 10 ticks of our own change: the server's copy of the gait can echo late.
        if (RoutesClient.ICY && ticks - gearReadAt >= GEAR_READ_EVERY && ticks - gearChangedAt > 10) {
            gearReadAt = ticks;
            int g = Gait.read(horse);
            if (g != gear && g == lastRead) {
                if (g <= 0) { end("halted", true); return; }
                Routes.LOG.info("[forgeward_routes] auto-ride: the rider shifted to gear {}", g);
                wantGear = g; gear = g; gearChangedAt = ticks;
            }
            lastRead = g;
        }

        double x = horse.getX(), y = horse.getY(), z = horse.getZ();
        double step = Math.hypot(x - prevX, z - prevZ);
        boolean snapped = step > 3;
        if (snapped) { snapBacks++; snapUntil = ticks + 100; maker.forget(); reanchor(); }
        else { moved += step; speed = speed * 0.7 + Math.max(step, 0.02) * 0.3; }
        prevX = x; prevZ = z;
        boolean ground = horse.onGround(), water = horse.isInWater();
        // Far off the lane after a long way round: the lane starts again here, on the same heading.
        double lo = laneOff(x, z);
        worstOff = Math.max(worstOff, lo);
        if (lo > RoutesClient.AUTO_LANE.get() + 1.5) reanchor();

        boolean quiet = !(RoutesClient.TEST && testNoQuietHold) && Replay.quiet(speed);
        if (quiet && !wasQuiet) quietHolds++;
        wasQuiet = quiet;

        // Land not loaded ahead on the heading: a walk.
        boolean landAhead = false;
        float cr = course * Mth.DEG_TO_RAD;
        double hx = -Mth.sin(cr), hz = Mth.cos(cr);
        for (double a : LAND_AHEAD) if (!mc.level.getChunkSource().hasChunk(Mth.floor(x + hx * a) >> 4, Mth.floor(z + hz * a) >> 4)) landAhead = true;

        // ---- the footing plan ----
        boolean mob = false;
        // Never plan from mid-air: from the top of a jump the lane below reads as a drop past max_drop (1c W2 halted "cliff" over a
        // 2-high wall). The plan in hand carries the jump; it re-plans on landing. A real drop is seen from the ground, before the edge.
        boolean airborne = !horse.onGround() && !horse.isInWater() && !horse.isInLava();
        if (airborne) airTicks++;
        if (!airborne && (plan == null && waitMob == 0 || ticks - planAt >= PLAN_EVERY || plan != null && offPlan(x, z))) {
            planAt = ticks;
            turnSincePlan = 0;
            if (ticks % 100 == 0) maker.forget();
            Route line = lane(x, y, z);
            double[] o = new double[2];
            line.project(x, y, z, 0, Math.min(line.length, 6), o);
            double arc = o[0];
            double clear = RoutesClient.HOSTILE_BERTH.get();
            double[][] mobs = mobsNear(mc, clear);
            Footing.Plan np = makePlan(line, mobs, x, y, z, water, arc, RoutesClient.AUTO_AHEAD.get());
            // A hostile's wide berth leaves no way: try passing it closer (its body alone) before calling it in the way.
            if (np.status == Footing.MOB && clear > 0 && isHostile(mobs, np.mobHit)) {
                double[][] tight = mobsNear(mc, 0);
                Footing.Plan np2 = makePlan(line, tight, x, y, z, water, arc, RoutesClient.AUTO_AHEAD.get());
                if (np2.status != Footing.MOB || !isHostile(tight, np2.mobHit)) { np = np2; mobs = tight; }
            }
            hostileAt = MobCircles.hostileAt(mobs, x, z);
            // A hostile blocking the footing with no way round: the same as any obstacle (ride up, halt, say why). Never wait for it.
            Entity hostileIn = null;
            if (np.status == Footing.MOB) {
                Footing.Plan bare = makePlan(line, new double[0][], x, y, z, water, arc, RoutesClient.AUTO_AHEAD.get());
                if (bare.status == Footing.GO && isHostile(mobs, np.mobHit)) hostileIn = mc.level.getEntity((int) mobs[np.mobHit][3]);
                if (hostileIn != null) waitMob = 0;
                else if (bare.status == Footing.GO) {
                    mob = true;
                    if (waitMob == 0) { mobWaits++; mobSince = ticks; }
                    waitMob = Math.max(1, ticks - mobSince);
                    if (waitMob >= RoutesClient.AUTO_MOB_WAIT.get()) {
                        Entity e = mobs.length == 0 ? null : mc.level.getEntity((int) mobs[Math.max(0, np.mobHit)][3]);
                        if (e != null) { endOn("in_the_way", e); return; }
                    }
                    plan = null;
                } else np = bare;
            } else waitMob = 0;
            if (!mob) {
                haltAlong = Double.NaN; haltKey = null; haltArgs = null; landSlow = false;
                if (np.status == Footing.GO) { plan = np; noWay = 0; }
                else {
                    // No way through the lane: ride up to as far as it got, slow, and halt there saying why.
                    boolean noLand = np.status == Footing.NO_LAND;
                    double got = np.reachedArc - arc;
                    Footing.Plan part = got > 3 ? makePlan(line, mobs, x, y, z, water, arc, got - 1) : null;
                    if (part != null && part.status == Footing.GO) { plan = part; noWay = 0; setHalt(np, part.length(), noLand); haltHostile(hostileIn, x, z); }
                    else {
                        plan = null;
                        if (noWay == 0) Routes.LOG.info("[forgeward_routes] auto-ride: no way on, {} ahead", Math.round(Math.max(0, got)));
                        noWay += PLAN_EVERY;
                        setHalt(np, 0, noLand);
                        // Named before the end check: 1b ended "blocked, nothing named" because the end came first.
                        haltHostile(hostileIn, x, z);
                        if (noWay >= NO_WAY_TICKS) { endHalt(); return; }
                    }
                    if (noLand) landSlow = true;
                }
                if (plan != null) {
                    if (plan.side != 0 && planSide != 0 && plan.side != planSide) sideSwitches++;
                    if (plan.side != 0 || !MobCircles.testOldCap) planSide = plan.side;
                }
                if (plan != null) water(mc, plan, x, z, water);
                HorsePlan.publish("auto", horse, plan, state());
            }
        } else if (waitMob > 0) mob = true;
        if (landAhead) landSlow = true;

        forward = !(quiet || mob || noWay > 0);
        if (plan != null && plan != lastSaid && ticks - lastDetourAt > 100) sayDetour(mc);

        double along = 0, side = 0;
        if (plan != null) { double[] w = plan.where(x, z); along = w[0]; side = w[1]; }

        // ---- a stop ahead: halt at the edge, then say why ----
        if (!Double.isNaN(haltAlong) && plan != null) {
            double left = haltAlong - along;
            if (left <= Math.max(0.6, speed * 5)) { forward = false; if (speed < 0.06 || left <= 0.2) { endHalt(); return; } }
        }

        if (flying && !airborne && ++awaitTicks > CHARGE + 8) flying = false;
        boolean awaiting = flying && !airborne && !(RoutesClient.TEST && Replay.testOldRetrigger);
        if (plan != null && ground && !water && !charging && !awaiting && forward) {
            int ji = plan.nextJump(along);
            if (ji > 0) {
                Footing.Point jp = plan.pts.get(ji);
                boolean hop = jp.edge == Footing.E_HOP;
                double front = hop ? plan.pts.get(ji - 1).along - along : jp.along - along - 0.25;
                double target;
                if (hop) target = 0.2;
                else { double[] t = Footing.takeOff(fh, jp.rise, speed); target = Double.isNaN(t[0]) ? 0.3 : Math.min(t[1], t[0] + 0.4); }
                if (front - speed * (CHARGE + 1) <= target && front < 14) {
                    chargeLeft = CHARGE; chargeHeld = 0;
                    jumps++;
                    flying = true; airborne = false; awaitTicks = 0;
                    Routes.LOG.info("[forgeward_routes] auto-ride jump: {} {}, face {} ahead, take-off planned {} before it, speed {} b/s",
                            hop ? "gap, landing" : "obstacle", String.format("%+.1f", jp.rise), String.format("%.1f", front), String.format("%.1f", target), String.format("%.1f", speed * 20));
                }
            }
        }
        if (charging && plan != null) {
            int ji = plan.nextJump(along - 1);
            double front = ji > 0 ? plan.pts.get(ji).along - along - 0.25 : 99;
            if (RoutesClient.TEST && Replay.testOldEarlyRelease && front <= 0.15 && chargeHeld >= 9 && chargeLeft > 0) chargeLeft = 0;   // 1.3.0 S4: the full charge is held (Footing.chargeScale)
        }
        if (flying && !airborne && !ground) airborne = true;
        if (flying && airborne && (ground || water)) { flying = false; airborne = false; }
        charging = chargeLeft > 0;
        if (charging) { chargeLeft--; chargeHeld++; }

        // ---- steering: pursue the plan, lean against a current; with no plan, the heading ----
        double aimX = x + hx * 6, aimZ = z + hz * 6;
        if (plan != null) {
            double look = MobCircles.look(Mth.clamp(1.5 + speed * 20 * 0.35, 2.5, 7.0), hostileAt);
            double[] a = plan.at(along + look), b = plan.at(along + look + 0.5);
            if (water) drift = Mth.clamp(drift + side * 0.1, -20, 20); else drift *= 0.9;
            double dx = b[0] - a[0], dz = b[2] - a[2], dl = Math.max(1e-6, Math.hypot(dx, dz));
            double lean = Mth.clamp(drift * 0.15, -3, 3);
            aimX = a[0] + dz / dl * lean;
            aimZ = a[2] - dx / dl * lean;
        }
        double dx = aimX - x, dz = aimZ - z;
        if (dx * dx + dz * dz > 0.01) {
            float target = (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90F;
            float r = ground || water ? YAW_RATE : YAW_RATE_AIR;
            yaw = Footing.steer(yaw, target, r);
        }

        // ---- stuck: pressing on and going nowhere ----
        if (!forward || Math.hypot(x - anchorX, z - anchorZ) > 1 || Math.abs(y - anchorY) > 1) { anchorX = x; anchorY = y; anchorZ = z; anchorTick = ticks; }
        else if (ticks - anchorTick > STUCK_TICKS) { lastEndWhat = "stuck pressing on for " + STUCK_TICKS + " ticks"; end("blocked", false); return; }

        // ---- the gait: the rider's; slower for tight bends, rough ground, a stop ahead, unloaded land or lag; never before a jump ----
        if (ground && !charging && gear > 0 && ticks - gearChangedAt > 30 && speed > 0.05) topEst = topEst * 0.9 + speed / FRAC[Math.min(4, gear)] * 0.1;
        int target = wantGear;
        double cap = 1e9;
        if (plan != null) {
            double brake = 4 + speed * 25;
            double bend = plan.bend(along, along + brake);
            cap = bend > 110 ? 0.15 : bend > 55 ? 0.25 : bend > 25 ? 0.40 : 1e9;
            int rough = 0;
            for (Footing.Point q : plan.pts) if (q.along > along && q.along < along + brake && Math.abs(q.rise) > 0.6) rough++;
            if (rough >= 3) cap = Math.min(cap, 0.40);
        }
        while (target > Follower.WALK && topEst * FRAC[target] > cap) target--;
        if (!Double.isNaN(haltAlong) && plan != null) {
            double left = haltAlong - along;
            if (left < 6) target = Math.min(target, Follower.WALK);
            else if (left < 14) target = Math.min(target, Follower.TROT);
        }
        if (landSlow) target = Math.min(target, Follower.WALK);
        if (ticks < snapUntil) target = Math.min(target, Follower.TROT);
        int radius = RoutesClient.PREGEN_RADIUS.get();
        if (x * x + z * z > (double) radius * radius) target = Math.min(target, Follower.CANTER);
        int nj = plan == null ? -1 : plan.nextJump(along);
        boolean jumpNear = nj > 0 && plan.pts.get(nj).along - along <= JUMP_NEAR || !ground && !water;
        if (jumpNear && Double.isNaN(haltAlong)) target = Math.max(target, Follower.CANTER);
        target = Math.max(Follower.WALK, target);
        if (target != gear && (target < gear || ticks - gearChangedAt >= 20)) {
            gear = Gait.set(horse, gear, target);
            gearChangedAt = ticks;
        }
        if (gear <= Follower.WALK) walkTicks++;
        lowestGear = Math.min(lowestGear, gear);

        if (RoutesClient.SS) SsLink.ease(yaw);
    }

    /** The last word on this tick's input: after Icy's gait and Shoulder Surfing's rotation of the keys. */
    static void input(Input in) {
        if (!active) return;
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;
        in.up = forward; in.down = false; in.left = false; in.right = false;
        in.forwardImpulse = forward ? 1F : 0F;
        in.leftImpulse = 0F;
        in.jumping = charging;
        if (freeLook) { horse.setYRot(yaw); lastYaw = p.getYRot(); }
        else { p.setYRot(yaw); lastYaw = yaw; }
    }

    // ---- the lane ----

    private static void reanchor() {
        if (horse == null) return;
        laneX = horse.getX(); laneZ = horse.getZ();
        plan = null;
    }

    private static double laneOff(double x, double z) {
        float cr = course * Mth.DEG_TO_RAD;
        double hx = -Mth.sin(cr), hz = Mth.cos(cr);
        return Math.abs((x - laneX) * hz - (z - laneZ) * hx);
    }

    /** A straight line along the heading through the lane's anchor, from just behind the horse, its heights traced off the ground. */
    private static Route lane(double x, double y, double z) {
        return lane(probe, fh, course, laneX, laneZ, x, y, z, RoutesClient.AUTO_AHEAD.get() + 8);
    }

    static Route lane(Footing.Probe probe, Footing.Horse fh, float course, double laneX, double laneZ, double x, double y, double z, int n) {
        double cr = Math.toRadians(course);
        double hx = -Math.sin(cr), hz = Math.cos(cr);
        double t0 = (x - laneX) * hx + (z - laneZ) * hz;
        double[] px = new double[n], py = new double[n], pz = new double[n];
        double gy = y;
        for (int i = 0; i < n; i++) {
            double s = t0 - 2 + i;
            px[i] = laneX + hx * s; pz[i] = laneZ + hz * s;
            if (i >= 2) {
                Footing.Col c = Footing.column(probe, fh, Mth.floor(px[i]), Mth.floor(pz[i]), gy);
                if (c.state == Footing.OK || c.state == Footing.OK_WATER) gy = c.floor;
            }
            py[i] = gy;
        }
        return new Route(px, py, pz, new byte[n]);
    }

    static Footing.Ask ask(double half, double ahead, double[][] mobs) {
        Footing.Ask ask = new Footing.Ask();
        ask.half = half;
        ask.ahead = ahead;
        ask.pull = 0.8;
        ask.maxNodes = 3000;
        ask.mobs = mobs;
        return ask;
    }

    private static Footing.Plan makePlan(Route line, double[][] mobs, double x, double y, double z, boolean water, double arc, double ahead) {
        Footing.Ask ask = ask(RoutesClient.AUTO_LANE.get(), ahead, mobs);
        if (!MobCircles.testOldCap) ask.side = planSide;
        long t0 = System.nanoTime();
        Footing.Plan np = Footing.plan(maker, line, fh, ask, x, y, z, water, arc);
        planMsMax = Math.max(planMsMax, (System.nanoTime() - t0) / 1e6);
        plans++;
        return np;
    }

    private static boolean offPlan(double x, double z) {
        if (plan == null) return true;
        double[] w = plan.where(x, z);
        return Math.abs(w[1]) > 1.2 || w[0] > plan.length() - 6;
    }

    private static void setHalt(Footing.Plan np, double at, boolean noLand) {
        haltAlong = at;
        Component named = null; String id = "nothing named";
        if (np.whatAt != null) { named = probe.name(np.whatAt[0], np.whatAt[1], np.whatAt[2]); id = probe.id(np.whatAt[0], np.whatAt[1], np.whatAt[2]); }
        if (noLand) { haltKey = "no_land"; haltWhat = "land ahead not loaded"; haltArgs = null; return; }
        String why = switch (np.whatState) {
            case Footing.DROP -> "cliff";
            case Footing.TOO_HIGH -> "wall";
            case Footing.HURTS -> "hurts";
            default -> "blocked";
        };
        haltKey = why;
        haltWhat = id + ", " + why + ", got " + Math.round(np.reachedArc) + " along the lane";
        haltArgs = new Object[] {named == null ? Component.literal("?") : named};
    }

    /** A hostile with no way round it is what the halt names (push-through: an obstacle like any other). */
    private static void haltHostile(Entity hostileIn, double x, double z) {
        if (hostileIn == null) return;
        double gap = Math.hypot(hostileIn.getX() - x, hostileIn.getZ() - z);
        haltKey = "hostile";
        haltWhat = hostileIn.getType().getDescriptionId() + " " + String.format("%.1f", gap) + " from the horse, no way round";
        haltArgs = new Object[] {hostileIn.getType().getDescription()};
    }

    private static void endHalt() {
        endKey = haltKey == null ? "blocked" : haltKey;
        lastEndWhat = haltWhat == null ? "" : haltWhat;
        endArgs = haltArgs;
        Routes.LOG.info("[forgeward_routes] auto-ride halt: {}", lastEndWhat);
        end(endKey, false);
    }

    /**
     * A worked lane, run once at start-up: null when right, otherwise what went wrong. Flat ground at 64 heading east (yaw -90) with one
     * thing at x 12 at a time; the lane is 4 either side, 20 ahead. {what, expected status, expected why}.
     */
    public static String selfCheck() {
        Footing.Horse h = new Footing.Horse().withJump(0.7);
        String[] cases = {"open", "trunk", "wall2", "wall4", "drop2", "drop5", "pool6"};
        for (String c : cases) {
            Footing.Probe p = (x, y, z) -> {
                boolean past = x >= 12;
                if ("drop2".equals(c) && past) return y <= 61 ? Footing.code(Footing.SOLID, 1) : Footing.code(Footing.AIR, 0);
                if ("drop5".equals(c) && past) return y <= 58 ? Footing.code(Footing.SOLID, 1) : Footing.code(Footing.AIR, 0);
                if ("pool6".equals(c) && x >= 12 && x < 18 && y >= 62 && y <= 63) return Footing.code(Footing.WATER, 1);
                if (y <= 63) return Footing.code(Footing.SOLID, 1);
                if ("trunk".equals(c) && x == 12 && z == 0 && y <= 70) return Footing.code(Footing.SOLID, 1);
                if ("wall2".equals(c) && x >= 12 && x <= 13 && y <= 65) return Footing.code(Footing.SOLID, 1);
                if ("wall4".equals(c) && x >= 12 && x <= 13 && y <= 67) return Footing.code(Footing.SOLID, 1);
                return Footing.code(Footing.AIR, 0);
            };
            Route line = lane(p, h, -90F, 0.5, 0.5, 0.5, 64, 0.5, 28);
            Footing.Maker m = new Footing.Maker(p);
            double[] o = new double[2];
            line.project(0.5, 64, 0.5, 0, 6, o);
            Footing.Plan pl = Footing.plan(m, line, h, ask(4, 20, new double[0][]), 0.5, 64, 0.5, false, o[0]);
            int jumpsSeen = 0; double off = 0; boolean wet = false;
            for (Footing.Point q : pl.pts) { if (q.edge == Footing.E_JUMP) jumpsSeen++; off = Math.max(off, Math.abs(q.z - 0.5)); wet |= q.water; }
            String got = c + ": status " + pl.status + " why " + pl.whatState + " jumps " + jumpsSeen + " off " + String.format("%.1f", off);
            switch (c) {
                case "open", "drop2" -> { if (pl.status != Footing.GO || jumpsSeen != 0 || off > 0.6) return got; }
                case "trunk" -> { if (pl.status != Footing.GO || off < 1.0) return got; }
                case "wall2" -> { if (pl.status != Footing.GO || jumpsSeen != 1) return got; }
                case "wall4" -> { if (pl.status != Footing.NO_WAY || pl.whatState != Footing.TOO_HIGH || pl.reachedArc < 8) return got; }
                case "drop5" -> {
                    if (pl.status != Footing.NO_WAY || pl.whatState != Footing.DROP || pl.reachedArc < 8) return got;
                    // The partial plan up to where it got: it rides to the edge and halts there.
                    Footing.Plan part = Footing.plan(m, line, h, ask(4, pl.reachedArc - o[0] - 1, new double[0][]), 0.5, 64, 0.5, false, o[0]);
                    if (part.status != Footing.GO || part.length() < 6) return got + ", partial " + part.status;
                }
                case "pool6" -> { if (pl.status != Footing.GO || !wet) return got + " wet " + wet; }
                default -> { }
            }
        }
        // Something dead on the line: the side asked for is the side taken.
        Footing.Probe flat = (x, y, z) -> y <= 63 ? Footing.code(Footing.SOLID, 1) : Footing.code(Footing.AIR, 0);
        Route line = lane(flat, h, -90F, -191.5, -1343.5, -180.5, 64, -1343.5, 28);
        for (int want : new int[] {1, -1}) {
            Footing.Ask a = ask(4, 20, new double[][] {{-170.5, -1343.5, 2.3, 1, 1}});
            a.side = want;
            double[] o = new double[2];
            line.project(-180.5, 64, -1343.5, 0, 6, o);
            Footing.Plan pl = Footing.plan(new Footing.Maker(flat), line, h, a, -180.5, 64, -1343.5, false, o[0]);
            if (pl.status != Footing.GO || pl.side != want) return "asked for side " + want + ": status " + pl.status + " side " + pl.side;
        }
        return null;
    }

    // ---- water: swim rivers and lakes; stop at the sea, or at water wider than it can see across ----

    private static void water(Minecraft mc, Footing.Plan pl, double x, double z, boolean inWater) {
        if (inWater) return;
        double along = pl.where(x, z)[0];
        Footing.Point first = null;
        for (Footing.Point q : pl.pts) if (q.water && q.along > along) { first = q; break; }
        if (first == null) return;
        BlockPos at = BlockPos.containing(first.x, first.floor - 0.5, first.z);
        String refuse = null;
        int width = -1;
        if (!RoutesClient.AUTO_SEA.get() && mc.level.getBiome(at).is(BiomeTags.IS_OCEAN)) refuse = "sea";
        else {
            float cr = course * Mth.DEG_TO_RAD;
            double hx = -Mth.sin(cr), hz = Mth.cos(cr);
            int max = RoutesClient.AUTO_MAX_SWIM.get();
            for (int k = 1; k <= max; k++) {
                int bx = Mth.floor(first.x + hx * k), bz = Mth.floor(first.z + hz * k);
                Footing.Col c = Footing.column(probe, fh, bx, bz, first.floor);
                if (c.state == Footing.UNKNOWN) { refuse = "wide_water"; break; }
                if (c.state == Footing.OK) { width = k; break; }
            }
            if (refuse == null && width < 0) refuse = "wide_water";
        }
        if (refuse == null) return;
        haltAlong = Math.max(0, first.along - fh.half - 0.6);
        haltKey = refuse;
        haltWhat = "sea".equals(refuse) ? "the sea ahead" : "open water ahead wider than " + RoutesClient.AUTO_MAX_SWIM.get() + " or past loaded land";
        haltArgs = null;
    }

    // ---- mobs ----

    /** The mob circles round the lane (MobCircles: hostiles with a berth, push-through). */
    private static double hostileAt = 1e9;
    private static int planSide, sideSwitches;
    public static int lastSideSwitches;

    private static double[][] mobsNear(Minecraft mc, double berth) {
        boolean through = MobCircles.chargeReady(horse);
        if (through) chargePlans++;
        float cr = course * Mth.DEG_TO_RAD;
        return MobCircles.near(mc, horse, RoutesClient.AUTO_AHEAD.get() + RoutesClient.AUTO_LANE.get(), -Mth.sin(cr), Mth.cos(cr), berth, fh.half, seen, through, RoutesClient.AUTO_LANE.get());
    }

    private static boolean isHostile(double[][] mobs, int i) { return MobCircles.hostile(mobs, i); }

    private static void sayDetour(Minecraft mc) {
        lastSaid = plan;
        double worst = 0;
        for (Footing.Point q : plan.pts) if (q.along < 10) worst = Math.max(worst, q.off);
        if (worst < 1.0) return;
        detours++;
        lastDetourAt = ticks;
        Routes.LOG.info("[forgeward_routes] auto-ride detour: up to {} off the lane on this plan", String.format("%.1f", worst));
    }

    private static void endOn(String why, Entity e) {
        double d = Math.hypot(e.getX() - horse.getX(), e.getZ() - horse.getZ());
        lastEndWhat = e.getType().getDescriptionId() + " " + String.format("%.1f", d) + " from the horse" + ("in_the_way".equals(why) ? ", waited " + waitMob + " ticks" : "");
        endArgs = new Object[] {e.getType().getDescription(), Math.round(d)};
        endKey = why;
        end(why, false);
    }

    /**
     * Off. keepGait: the rider took over (the key, S or jump), so Icy's own gait carries on as before the key. Otherwise the horse halts:
     * an engaged Icy gear is a cruise of its own, so a stop for a reason sets gear 0, as Replay does.
     */
    public static void end(String why, boolean keepGait) {
        if (!active) return;
        active = false;
        lastEnd = why;
        if (horse != null && horse.isAlive() && RoutesClient.ICY) {
            int to = keepGait ? wantGear : 0;
            if (to != gear) gear = Gait.set(horse, gear, to);
        }
        lastSideSwitches = sideSwitches; lastJumps = jumps; lastDetours = detours; lastPlans = plans; lastTicks = ticks; lastQuietHolds = quietHolds; lastSnapBacks = snapBacks;
        lastOtherDamage = otherDamage; lastMobWaits = mobWaits; lastWalkTicks = walkTicks; lastLowestGear = lowestGear; lastMoved = moved; lastPlanMsMax = planMsMax;
        lastCourseTurned = Math.abs(Mth.wrapDegrees(course - course0)); lastWorstOff = worstOff;
        lastAttacks = attacks; lastChargePlans = chargePlans; lastHostilesKeptClear = seen.count(); lastHostileNearest = seen.gap();
        Routes.LOG.info("[forgeward_routes] auto-ride end ({}): {}moved {}, {} ticks, heading turned {} degrees; plans {} (slowest {} ms), jumps {}, detours {}, mob waits {}, quiet holds {}, snap-backs {}, walk ticks {}, lowest gear {}, attacks ridden through {}, other damage {}, hostiles kept clear of {} (nearest gap {}), plans riding through on Icy's ready charge {}, airborne ticks not planned {}, plan side switches {}",
                why, lastEndWhat.isEmpty() ? "" : lastEndWhat + "; ", Math.round(moved), ticks, Math.round(lastCourseTurned) + " (worst off the lane " + String.format("%.1f", worstOff) + ")", plans, String.format("%.1f", planMsMax), jumps, detours, mobWaits,
                quietHolds, snapBacks, walkTicks, lowestGear, attacks, otherDamage, lastHostilesKeptClear, lastHostileNearest < 0 ? "none" : String.format("%.1f", lastHostileNearest), chargePlans, airTicks, sideSwitches);
        if (!"left".equals(why) && !"route".equals(why)) {
            String key = endKey != null ? endKey : why;
            RoutesClient.say(endArgs != null ? Component.translatable(Routes.MOD_ID + ".auto.end." + key, endArgs) : Component.translatable(Routes.MOD_ID + ".auto.end." + key));
        }
        HorsePlan.publish("auto", horse, null, "off");
        horse = null;
        plan = null;
        endArgs = null;
        endKey = null;
    }
}
