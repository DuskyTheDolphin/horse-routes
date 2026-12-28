package com.forgeward.routes;

import java.util.ArrayList;
import java.util.List;

/**
 * Where to aim along a route, given where the horse is. No game classes: Replay feeds it positions and applies the answer.
 *
 * It only ever looks along the route near where it already is, so a hairpin or a route that crosses itself can't make it skip
 * ahead. After a rubber-band the window opens backward, because the server has just put the horse behind where it was.
 */
public final class Follower {
    public static final int WALK = 1, TROT = 2, CANTER = 3, GALLOP = 4;
    private static final double BACK_WINDOW = 2, SNAP_WINDOW = 150;

    public final Route route;      // in travel direction
    private final List<double[]> jumps = new ArrayList<>();   // {arc, scale in tenths}
    private final byte[] tight;    // gear cap at each point, from the bend there
    private int nextJump;

    public double arc, off;        // where we are, how far from the line
    public double aimX, aimY, aimZ;
    public int gearCap = GALLOP;
    public int jumpNow;            // non-zero on the tick a jump should start charging: the scale in tenths
    public boolean arrived;

    public Follower(Route forward, boolean reverse, double startArcForward) {
        route = forward.travelled(reverse);
        for (int i = 0; i < route.size(); i++)
            if ((route.flags[i] & Route.F_JUMP) != 0) jumps.add(new double[] {route.s[i], Math.max(4, Route.jumpScale(route.flags[i]))});
        tight = new byte[route.size()];
        for (int i = 0; i < route.size(); i++) tight[i] = (byte) capForBend(bendAt(route.s[i]));
        arc = reverse ? forward.length - startArcForward : startArcForward;
        syncJump();
    }

    public int jumpsPlanned() { return jumps.size(); }
    /** Arc of the next take-off, or infinity. */
    public double nextJumpArc() { return nextJump < jumps.size() ? jumps.get(nextJump)[0] : Double.POSITIVE_INFINITY; }
    /** The ground runs out before the planned take-off: go from here instead. */
    public void pullJump(double arc) { if (nextJump < jumps.size() && arc < jumps.get(nextJump)[0]) jumps.get(nextJump)[0] = arc; }

    private double bendAt(double p) {
        if (p < 3 || p > route.length - 3) return 0;   // the ends have no bend: at() clamps there
        double[] a = route.at(p - 3), b = route.at(p), c = route.at(p + 3);
        double h1 = Math.atan2(b[2] - a[2], b[0] - a[0]), h2 = Math.atan2(c[2] - b[2], c[0] - b[0]);
        double d = Math.toDegrees(h2 - h1);
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        return Math.abs(d);
    }

    private static int capForBend(double deg) { return deg > 110 ? WALK : deg > 55 ? TROT : deg > 25 ? CANTER : GALLOP; }

    private void syncJump() {
        nextJump = 0;
        while (nextJump < jumps.size() && jumps.get(nextJump)[0] < arc - 1) nextJump++;
    }

    /** v = the horse's speed in blocks per tick. teleported = it just jumped back or sideways (the server moved it). */
    public void step(double px, double py, double pz, double v, boolean teleported) {
        double[] out = new double[2];
        route.project(px, py, pz, arc - (teleported ? SNAP_WINDOW : BACK_WINDOW), arc + 4 + v * 20, out);
        arc = out[0];
        off = out[1];
        if (teleported) syncJump();
        arrived = arc >= route.length - 1.5;

        double brake = 4 + v * 25;
        int cap = GALLOP;
        int a = route.segmentAt(arc), b = route.segmentAt(Math.min(route.length, arc + brake)) + 1;
        for (int i = a; i <= b && i < tight.length; i++) if (tight[i] < cap) cap = tight[i];
        gearCap = cap;

        double look = cap == WALK ? 2.5 : cap == TROT ? 3.5 : cap == CANTER ? 5 : 5 + v * 8;
        double[] aim = route.at(arc + look);
        aimX = aim[0]; aimY = aim[1]; aimZ = aim[2];

        jumpNow = 0;
        if (nextJump < jumps.size()) {
            double[] j = jumps.get(nextJump);
            double left = j[0] - arc;
            if (left < -1) nextJump++;
            else if (left <= v * (j[1] + 1) + 0.2) { jumpNow = (int) Math.min(10, j[1]); nextJump++; }
        }
    }

    /** The whole route's nearest point, in the route's own forward arc: out[0] = arc, out[1] = distance. */
    public static double[] nearest(Route r, double px, double py, double pz) {
        double[] out = new double[2];
        r.project(px, py, pz, 0, r.length, out);
        return out;
    }

    /** A worked ride along a known line, run once at start-up: null when it's right, otherwise what went wrong. */
    static String selfCheck() {
        int n = 200;
        double[] x = new double[n], y = new double[n], z = new double[n];
        byte[] f = new byte[n];
        for (int i = 0; i < n; i++) { x[i] = i < 100 ? i : 100; y[i] = 64; z[i] = i < 100 ? 0 : i - 100; }
        f[50] = Route.withScale(Route.F_JUMP, 7);
        f[53] = (byte) Route.F_LAND;
        Route r = new Route(x, y, z, f).simplified(0.35);
        Route back = Route.decode(r.encode());
        if (back == null || back.size() != r.size()) return "codec";
        if (Math.abs(back.length - r.length) > 0.5 || r.size() > 12) return "simplify " + r.size();
        for (boolean rev : new boolean[] {false, true}) {
            Follower w = new Follower(back, rev, rev ? back.length : 0);
            double[] p = back.at(rev ? back.length : 0);
            int jumps = 0;
            for (int t = 0; t < 2000 && !w.arrived; t++) {
                w.step(p[0], p[1], p[2], 0.3, false);
                if (w.off > 3) return "off " + w.off;
                if (w.jumpNow > 0) jumps++;
                double dx = w.aimX - p[0], dz = w.aimZ - p[2], d = Math.hypot(dx, dz);
                if (d > 1e-6) { p[0] += dx / d * 0.3; p[2] += dz / d * 0.3; }
            }
            if (!w.arrived) return "never arrived, reverse " + rev;
            if (jumps != 1) return "jumps " + jumps + ", reverse " + rev;
        }
        // On the line is square to it: 2 off a diagonal is 2 off, not inside the box round its ends.
        double[] a = {0, 64, 0}, b = {4, 64, 4};
        if (Math.abs(Replay.toSegment(2 - Math.sqrt(2), 2 + Math.sqrt(2), a, b) - 2) > 0.01 || Replay.toSegment(2, 2, a, b) > 0.01) return "corridor";
        return null;
    }
}
