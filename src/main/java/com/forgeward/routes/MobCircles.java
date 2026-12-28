package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The mobs a plan keeps out of, for routes and auto-ride alike: {x, z, radius, id, hostile 1/0}, handed to Footing as its mob
 * circles. Push-through: being attacked no longer stops any riding, and a hostile is an obstacle like any other. Passive mobs,
 * horses and players: their body + 0.2, as before. Hostiles: their body + the berth (riding.hostile_berth), so the plan steers
 * away from them. A berth never reaches over the horse itself (an attacker at its flank mustn't read as a wall), and a hostile
 * behind the horse is left out. Callers plan once with the berth, then with berth 0 if a hostile's berth was all that left no
 * way, and only then call a hostile "no way round".
 */
public final class MobCircles {
    private MobCircles() {}

    /** Per ride: the hostiles seen near the plan and the nearest gap between one and the horse. */
    static final class Seen {
        final Set<Integer> ids = new HashSet<>();
        double nearest = Double.MAX_VALUE;
        void clear() { ids.clear(); nearest = Double.MAX_VALUE; }
        int count() { return ids.size(); }
        /** -1 when none was seen. */
        double gap() { return ids.isEmpty() ? -1 : Math.max(0, nearest); }
    }

    /**
     * Icy's horse charge is ready (meter 100, on the ground): the plan rides straight through every mob but players. The push is
     * Icy's own (HorseCombat bash + shove); nothing here pushes or hurts anything.
     */
    static boolean chargeReady(AbstractHorse horse) { return horse.onGround() && Gait.charge(horse) >= 100; }

    /** r: how far round the horse to look. hx/hz: the way ahead (unit). half: the horse's half width. through: charge ready, players only. */
    static double[][] near(Minecraft mc, AbstractHorse horse, double r, double hx, double hz, double berth, double half, Seen seen, boolean through, double corridor) {
        AABB box = horse.getBoundingBox().inflate(r, 3, r);
        List<double[]> out = new ArrayList<>();
        for (Entity e : mc.level.getEntities(horse, box, e -> e instanceof LivingEntity && e.isAlive() && !e.isSpectator() && !Replay.notInTheWay(e, horse, mc.player))) {
            double body = e.getBbWidth() / 2;
            if (through && !(e instanceof net.minecraft.world.entity.player.Player)) continue;
            if (!(e instanceof Enemy)) { out.add(new double[] {e.getX(), e.getZ(), body + 0.2, e.getId(), 0}); continue; }
            double dx = e.getX() - horse.getX(), dz = e.getZ() - horse.getZ(), d = Math.hypot(dx, dz);
            if (seen != null) { seen.nearest = Math.min(seen.nearest, d - body - half); seen.ids.add(e.getId()); }
            // Kept until 2 past: dropped at 1, the plan turned back in while still beside it.
            if (dx * hx + dz * hz < (testOldCap ? -1 : -2)) continue;
            double rad = hostileRadius(body, berth, d, half, testOldCap ? LOOSE : berth > 0 ? HOLD : LOOSE);
            // A ring as wide as the corridor leaves no way past on either side, so the plan fell to the body-only one and passed far closer than
            // it had to: a Trail corridor is 3 either side and the ring is 3.0, so any horse over 1.4 wide went that way (offline, half 0.72).
            if (!testOldCap && berth > 0) rad = Math.min(rad, corridor - RING_ROOM - half);
            if (rad < 0.1) continue;
            out.add(new double[] {e.getX(), e.getZ(), rad, e.getId(), 1});
        }
        return out.toArray(new double[0][]);
    }

    /**
     * A hostile's circle. It never reaches over the horse, which would read as a wall, so a horse already inside the berth gets a circle
     * just short of where it stands. HOLD: no closer than now, so it holds the gap it has. LOOSE, for the body-only plan that's the last
     * resort before "no way round": it may come in by that much each plan. Berth plans used LOOSE until 1.1.1, and with a plan every 4
     * ticks that let the horse walk in past the berth. It's only half the story: see Footing.Ask.side for why it reached the ring so late.
     */
    static double hostileRadius(double body, double berth, double d, double half, double slack) { return Math.min(body + berth, d - half - slack); }

    /**
     * How far ahead on the plan to steer. Pursuit cuts inside a curve by about R - sqrt(R^2 - (look/2)^2): at a gallop's look of 5.4 that's
     * over half of a 3.0 ring, so a plan that keeps the berth still rode through it. Near a hostile it looks only as far as a walk does.
     */
    static double look(double look, double hostileAt) { return !testOldCap && hostileAt < NEAR_LOOK ? Math.min(look, 2.5) : look; }

    /** The nearest hostile circle in this plan's mobs, centre to centre; a charge ridden through has none. */
    static double hostileAt(double[][] mobs, double x, double z) {
        double best = 1e9;
        for (double[] m : mobs) if (m[4] > 0) best = Math.min(best, Math.hypot(m[0] - x, m[1] - z));
        return best;
    }

    /** Centre to centre, how near a hostile shortens the look. */
    static final double NEAR_LOOK = 11;
    static final double HOLD = 0.05, LOOSE = 0.3, RING_ROOM = 0.25;
    public static boolean testOldCap;

    static boolean hostile(double[][] mobs, int i) { return i >= 0 && i < mobs.length && mobs[i][4] > 0; }
}
