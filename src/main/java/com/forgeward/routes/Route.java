package com.forgeward.routes;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * A recorded line. No game classes in here, so the codec and the geometry can check themselves at start-up (RoutesClient's ready
 * line). Wire form: version byte, varint count, then per point zigzag varint deltas of x, y, z in eighths of a block and one
 * flags byte. Kept small because it travels with the world, to its owner's client and on clipboards: a long ride simplifies to
 * about 3 KB.
 */
public final class Route {
    public static final int F_JUMP = 1, F_LAND = 2, F_WATER = 4;
    /** The vanilla custom payload limit is 32767 bytes; leave room for the name and the rest of the Save packet. */
    public static final int MAX_BYTES = 30000;
    private static final int VERSION = 1;
    private static final double UNIT = 8.0;
    private static final double MAX_STEP = 64.0;

    public final double[] x, y, z;
    public final byte[] flags;
    public final double[] s;     // arc length at each point, horizontal
    public final double length;

    public Route(double[] x, double[] y, double[] z, byte[] flags) {
        this.x = x; this.y = y; this.z = z; this.flags = flags;
        s = new double[x.length];
        for (int i = 1; i < x.length; i++) s[i] = s[i - 1] + Math.hypot(x[i] - x[i - 1], z[i] - z[i - 1]);
        length = x.length == 0 ? 0 : s[x.length - 1];
    }

    public int size() { return x.length; }
    public static int jumpScale(byte f) { return (f >> 4) & 15; }
    public static byte withScale(int f, int scale) { return (byte) ((f & 15) | (Math.min(15, Math.max(0, scale)) << 4)); }

    /**
     * This line with the anchor's own two ends: a learned line may drift in the middle, never at its ends. Points within 1 of an
     * end give way to it.
     */
    public Route withEnds(Route a) {
        int n = size(), lo = 0, hi = n - 1, an = a.size();
        while (lo < n && Math.hypot(x[lo] - a.x[0], z[lo] - a.z[0]) < 1) lo++;
        while (hi >= lo && Math.hypot(x[hi] - a.x[an - 1], z[hi] - a.z[an - 1]) < 1) hi--;
        int m = Math.max(0, hi - lo + 1) + 2;
        double[] px = new double[m], py = new double[m], pz = new double[m];
        byte[] pf = new byte[m];
        px[0] = a.x[0]; py[0] = a.y[0]; pz[0] = a.z[0]; pf[0] = a.flags[0];
        for (int i = lo; i <= hi; i++) { px[i - lo + 1] = x[i]; py[i - lo + 1] = y[i]; pz[i - lo + 1] = z[i]; pf[i - lo + 1] = flags[i]; }
        px[m - 1] = a.x[an - 1]; py[m - 1] = a.y[an - 1]; pz[m - 1] = a.z[an - 1]; pf[m - 1] = a.flags[an - 1];
        return new Route(px, py, pz, pf);
    }

    /**
     * Startup self-check of the pinned ends: a straight 64-block recording, then 15 learned rides that each join 2 in and stop 2
     * short with a 1.5 bow in the middle. "ok" or what failed.
     */
    public static String endsCheck() {
        Route rec = new Route(new double[] {0.5, 64.5}, new double[] {64, 64}, new double[] {0.5, 0.5}, new byte[2]);
        Route pinned = rec, loose = rec;
        for (int ride = 0; ride < 15; ride++) {
            pinned = rode(pinned).withEnds(rec);
            loose = rode(loose);
            pinned = decode(pinned.encode());
            if (pinned == null) return "a pinned line didn't survive encoding at ride " + (ride + 1);
        }
        if (pinned.endsOff(rec) > 1e-6) return String.format("ends %.2f off after 15 rides", pinned.endsOff(rec));
        if (Math.abs(pinned.length - rec.length) > 2) return String.format("length %.1f after 15 rides, recorded %.1f", pinned.length, rec.length);
        if (loose.length > rec.length - 10) return String.format("the control didn't shrink (%.1f of %.1f)", loose.length, rec.length);
        boolean bowKept = false;
        for (int i = 0; i < pinned.size(); i++) bowKept |= Math.abs(pinned.z[i] - 0.5) > 1;
        return bowKept ? "ok" : "the learned middle was lost";
    }

    /** A ride of this line as 1.1.2 learned it: from 2 along to 2 short of the end, bowed 1.5 out at the middle. */
    private static Route rode(Route r) {
        double[] a = r.at(2), m = r.at(r.length / 2), b = r.at(r.length - 2);
        return new Route(new double[] {a[0], m[0], b[0]}, new double[] {a[1], m[1], b[1]}, new double[] {a[2], 2.0, b[2]}, new byte[3]);
    }

    /** How far this line's ends are from the anchor's, the worse of the two, horizontally. */
    public double endsOff(Route a) {
        return Math.max(Math.hypot(x[0] - a.x[0], z[0] - a.z[0]), Math.hypot(x[size() - 1] - a.x[a.size() - 1], z[size() - 1] - a.z[a.size() - 1]));
    }

    public Route reversed() {
        int n = size();
        double[] a = new double[n], b = new double[n], c = new double[n];
        byte[] f = new byte[n];
        for (int i = 0; i < n; i++) { a[i] = x[n - 1 - i]; b[i] = y[n - 1 - i]; c[i] = z[n - 1 - i]; f[i] = flags[n - 1 - i]; }
        return new Route(a, b, c, f);
    }

    /**
     * This route as ridden in that direction, with its jumps where they belong that way. Backward, a jump takes off a quarter of
     * its flight in from where it landed: from the landing spot itself it comes down exactly at the old take-off, at the very
     * edge, with no margin. A jump that climbed going forward is a drop this way, so no jump. A walked-off ledge is a climb
     * backward, so a sudden rise gets a jump.
     */
    public Route travelled(boolean reverse) {
        if (!reverse) return this;
        Route r = reversed();
        int n = size();
        for (int i = 0; i < n; i++) r.flags[i] &= F_WATER;
        List<double[]> takeOffs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if ((flags[i] & F_JUMP) == 0) continue;
            int land = i;
            for (int k = i + 1; k < n; k++) if ((flags[k] & F_LAND) != 0) { land = k; break; }
            if (y[land] <= y[i] + 0.5) takeOffs.add(new double[] {length - s[land] + (s[land] - s[i]) * 0.25, jumpScale(flags[i])});
        }
        for (int i = 1; i < n; i++) {
            double run = r.s[i] - r.s[i - 1], rise = r.y[i] - r.y[i - 1];
            if (rise <= 1.1 || run > 2.5) continue;
            boolean near = false;
            for (double[] t : takeOffs) near |= Math.abs(t[0] - r.s[i - 1]) < 3;
            if (!near) takeOffs.add(new double[] {r.s[i - 1], 7});
        }
        for (double[] t : takeOffs) r = r.withJumpAt(t[0], (int) t[1]);
        return r;
    }

    /** A copy with a take-off at this arc, on a new point there. */
    private Route withJumpAt(double arc, int scale) {
        int i = segmentAt(arc), n = size();
        double[] p = at(arc);
        double[] nx = new double[n + 1], ny = new double[n + 1], nz = new double[n + 1];
        byte[] nf = new byte[n + 1];
        System.arraycopy(x, 0, nx, 0, i + 1); System.arraycopy(y, 0, ny, 0, i + 1); System.arraycopy(z, 0, nz, 0, i + 1); System.arraycopy(flags, 0, nf, 0, i + 1);
        nx[i + 1] = p[0]; ny[i + 1] = p[1]; nz[i + 1] = p[2];
        nf[i + 1] = withScale((flags[i] & F_WATER) | F_JUMP, scale);
        System.arraycopy(x, i + 1, nx, i + 2, n - i - 1); System.arraycopy(y, i + 1, ny, i + 2, n - i - 1); System.arraycopy(z, i + 1, nz, i + 2, n - i - 1); System.arraycopy(flags, i + 1, nf, i + 2, n - i - 1);
        return new Route(nx, ny, nz, nf);
    }

    /** The stretch from arc a to arc b (a < b), with cut ends where they fall. */
    public Route slice(double a, double b) {
        a = Math.max(0, a); b = Math.min(length, b);
        int from = segmentAt(a) + 1, to = segmentAt(b);
        int inner = Math.max(0, to - from + 1), m = inner + 2;
        double[] p = at(a), q = at(b);
        double[] nx = new double[m], ny = new double[m], nz = new double[m];
        byte[] nf = new byte[m];
        nx[0] = p[0]; ny[0] = p[1]; nz[0] = p[2];
        for (int i = 0; i < inner; i++) { int k = from + i; nx[i + 1] = x[k]; ny[i + 1] = y[k]; nz[i + 1] = z[k]; nf[i + 1] = flags[k]; }
        nx[m - 1] = q[0]; ny[m - 1] = q[1]; nz[m - 1] = q[2];
        return new Route(nx, ny, nz, nf);
    }

    /** One line through these in turn: between pieces the horse rides straight across. */
    public static Route stitch(List<Route> pieces) {
        int m = 0;
        for (Route r : pieces) m += r.size();
        double[] nx = new double[m], ny = new double[m], nz = new double[m];
        byte[] nf = new byte[m];
        int at = 0;
        for (Route r : pieces) {
            System.arraycopy(r.x, 0, nx, at, r.size()); System.arraycopy(r.y, 0, ny, at, r.size());
            System.arraycopy(r.z, 0, nz, at, r.size()); System.arraycopy(r.flags, 0, nf, at, r.size());
            at += r.size();
        }
        return new Route(nx, ny, nz, nf);
    }

    /** Index of the segment holding arc position p. */
    int segmentAt(double p) {
        int lo = 0, hi = size() - 1;
        while (hi - lo > 1) { int m = (lo + hi) >>> 1; if (s[m] <= p) lo = m; else hi = m; }
        return lo;
    }

    /** Position at arc p, clamped to the ends. */
    public double[] at(double p) {
        int n = size();
        if (p <= 0) return new double[] {x[0], y[0], z[0]};
        if (p >= length) return new double[] {x[n - 1], y[n - 1], z[n - 1]};
        int i = segmentAt(p);
        double d = s[i + 1] - s[i], t = d <= 1e-9 ? 0 : (p - s[i]) / d;
        return new double[] {x[i] + (x[i + 1] - x[i]) * t, y[i] + (y[i + 1] - y[i]) * t, z[i] + (z[i + 1] - z[i]) * t};
    }

    /** Result: out[0] = arc, out[1] = distance. Height counts for half, so a bridge over a river stays apart from the water under it. */
    public void project(double px, double py, double pz, double from, double to, double[] out) {
        int a = segmentAt(Math.max(0, from)), b = Math.min(size() - 2, segmentAt(Math.min(length, to)));
        double best = Double.MAX_VALUE, arc = from;
        for (int i = a; i <= b; i++) {
            double vx = x[i + 1] - x[i], vz = z[i + 1] - z[i], len2 = vx * vx + vz * vz;
            double t = len2 <= 1e-9 ? 0 : ((px - x[i]) * vx + (pz - z[i]) * vz) / len2;
            t = t < 0 ? 0 : t > 1 ? 1 : t;
            double qx = x[i] + vx * t, qy = y[i] + (y[i + 1] - y[i]) * t, qz = z[i] + vz * t;
            double dx = px - qx, dy = (py - qy) * 0.5, dz = pz - qz, d = dx * dx + dy * dy + dz * dz;
            if (d <= best) { best = d; arc = s[i] + (s[i + 1] - s[i]) * t; }
        }
        out[0] = arc;
        out[1] = Math.sqrt(best);
    }

    /** Keeps the shape within the tolerance, every flagged point, and a point at least every 24 blocks. */
    public Route simplified(double tolerance) {
        int n = size();
        if (n < 3) return this;
        boolean[] keep = new boolean[n];
        keep[0] = keep[n - 1] = true;
        for (int i = 1; i < n - 1; i++)
            if ((flags[i] & (F_JUMP | F_LAND)) != 0 || (flags[i] & F_WATER) != (flags[i - 1] & F_WATER)) keep[i] = true;
        int prev = 0;
        for (int i = 1; i < n; i++) if (keep[i]) { rdp(prev, i, tolerance, keep); prev = i; }
        int last = 0;
        for (int i = 1; i < n; i++) {
            if (keep[i]) { last = i; continue; }
            if (s[i] - s[last] >= 24) { keep[i] = true; last = i; }
        }
        int m = 0;
        for (boolean k : keep) if (k) m++;
        double[] a = new double[m], b = new double[m], c = new double[m];
        byte[] f = new byte[m];
        for (int i = 0, j = 0; i < n; i++) if (keep[i]) { a[j] = x[i]; b[j] = y[i]; c[j] = z[i]; f[j++] = flags[i]; }
        return new Route(a, b, c, f);
    }

    private void rdp(int from, int to, double tol, boolean[] keep) {
        List<int[]> stack = new ArrayList<>();
        stack.add(new int[] {from, to});
        while (!stack.isEmpty()) {
            int[] r = stack.remove(stack.size() - 1);
            int a = r[0], b = r[1], worst = -1;
            double most = tol;
            double vx = x[b] - x[a], vz = z[b] - z[a], len2 = vx * vx + vz * vz;
            for (int i = a + 1; i < b; i++) {
                double t = len2 <= 1e-9 ? 0 : ((x[i] - x[a]) * vx + (z[i] - z[a]) * vz) / len2;
                t = t < 0 ? 0 : t > 1 ? 1 : t;
                double dx = x[i] - (x[a] + vx * t), dz = z[i] - (z[a] + vz * t), dy = y[i] - (y[a] + (y[b] - y[a]) * t);
                double d = Math.max(Math.hypot(dx, dz), Math.abs(dy) * 0.6);
                if (d > most) { most = d; worst = i; }
            }
            if (worst >= 0) { keep[worst] = true; stack.add(new int[] {a, worst}); stack.add(new int[] {worst, b}); }
        }
    }

    public byte[] encode() {
        ByteArrayOutputStream o = new ByteArrayOutputStream(size() * 4 + 8);
        o.write(VERSION);
        varint(o, size());
        long px = 0, py = 0, pz = 0;
        for (int i = 0; i < size(); i++) {
            long qx = Math.round(x[i] * UNIT), qy = Math.round(y[i] * UNIT), qz = Math.round(z[i] * UNIT);
            varint(o, zig(qx - px)); varint(o, zig(qy - py)); varint(o, zig(qz - pz));
            o.write(flags[i]);
            px = qx; py = qy; pz = qz;
        }
        return o.toByteArray();
    }

    /** Null for anything malformed: the bytes come from an item or a packet, so nothing here trusts them. */
    public static Route decode(byte[] d) {
        if (d == null || d.length < 2 || d.length > MAX_BYTES || d[0] != VERSION) return null;
        int[] p = {1};
        long n = readVar(d, p);
        if (n < 2 || n > d.length) return null;
        int c = (int) n;
        double[] x = new double[c], y = new double[c], z = new double[c];
        byte[] f = new byte[c];
        long ax = 0, ay = 0, az = 0;
        for (int i = 0; i < c; i++) {
            long a = readVar(d, p), b = a < 0 ? -1 : readVar(d, p), e = b < 0 ? -1 : readVar(d, p);
            if (e < 0 || p[0] >= d.length) return null;
            ax += unzig(a); ay += unzig(b); az += unzig(e);
            x[i] = ax / UNIT; y[i] = ay / UNIT; z[i] = az / UNIT;
            f[i] = d[p[0]++];
            if (Math.abs(x[i]) > 3.0e7 || Math.abs(z[i]) > 3.0e7 || Math.abs(y[i]) > 4096) return null;
            if (i > 0 && Math.hypot(x[i] - x[i - 1], z[i] - z[i - 1]) > MAX_STEP) return null;
        }
        return p[0] == d.length ? new Route(x, y, z, f) : null;
    }

    private static long zig(long v) { return (v << 1) ^ (v >> 63); }
    private static long unzig(long v) { return (v >>> 1) ^ -(v & 1); }

    private static void varint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
        o.write((int) v);
    }

    private static long readVar(byte[] d, int[] p) {
        long v = 0;
        for (int sh = 0; sh < 42; sh += 7) {
            if (p[0] >= d.length) return -1;
            int b = d[p[0]++];
            v |= (long) (b & 0x7F) << sh;
            if ((b & 0x80) == 0) return v;
        }
        return -1;
    }
}
