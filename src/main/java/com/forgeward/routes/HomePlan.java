package com.forgeward.routes;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * The way home over the player's own routes, as one line for Replay. No game classes. Routes join where an end of one comes
 * within 16 blocks of any point of another, no more than 4 apart in height, so a road under a bridge doesn't count. The search
 * runs out from Home, so one pass knows every route's way back, and the answer is the shortest total ride: along the routes,
 * plus the distance to the line and across each join, those two counted double because nobody has ridden them. The horse crosses
 * a join in a straight line, unrecorded; if something's in the way Replay stops and says so as it does anywhere.
 */
public final class HomePlan {
    public static final double JOIN = 16, JOIN_HEIGHT = 4, HOME_REACH = 16, AT_HOME = 3;
    /** Ground nobody recorded counts double, so it stays on ridden routes unless leaving them really saves time. */
    public static final double UNRECORDED = 2;

    public enum Kind { OK, AT_HOME, OUT_OF_RANGE, NOT_CONNECTED }

    public static final class Source {
        public final String name;
        public final Route route;
        public Source(String name, Route route) { this.name = name; this.route = route; }
    }

    public record Leg(double arc, String name) { }

    public Kind kind;
    public Route line;
    public final List<Leg> legs = new ArrayList<>();
    /** OUT_OF_RANGE: how far the nearest route that leads home is. */
    public double nearest;

    private static final class Node {
        final int route;
        final double arc;
        final List<Node> links = new ArrayList<>();
        final List<Double> costs = new ArrayList<>();
        double dist = Double.MAX_VALUE;
        Node prev;
        Node(int route, double arc) { this.route = route; this.arc = arc; }
        void link(Node o, double cost) { links.add(o); costs.add(cost); o.links.add(this); o.costs.add(cost); }
    }

    /** Which route ends meet which routes. Only changes with the routes, so it's kept: {route, end arc, other route, other arc, cost}. */
    public static List<double[]> joins(List<Source> src) {
        List<double[]> out = new ArrayList<>();
        double[] o = new double[2];
        for (int r = 0; r < src.size(); r++) {
            Route a = src.get(r).route;
            for (double end : new double[] {0, a.length}) {
                double[] e = a.at(end);
                for (int q = 0; q < src.size(); q++) {
                    if (q == r) continue;
                    Route b = src.get(q).route;
                    b.project(e[0], e[1], e[2], 0, b.length, o);
                    double[] on = b.at(o[0]);
                    double across = Math.hypot(e[0] - on[0], e[2] - on[2]);
                    if (across <= JOIN && Math.abs(e[1] - on[1]) <= JOIN_HEIGHT) out.add(new double[] {r, end, q, o[0], across});
                }
            }
        }
        return out;
    }

    private static Node node(List<List<Node>> by, int route, double arc) {
        for (Node n : by.get(route)) if (Math.abs(n.arc - arc) < 0.01) return n;
        Node n = new Node(route, arc);
        by.get(route).add(n);
        return n;
    }

    /** near = how close counts as in range to start. */
    public static HomePlan plan(List<Source> src, List<double[]> joins, double hx, double hy, double hz, double px, double py, double pz, double near) {
        HomePlan p = new HomePlan();
        List<List<Node>> by = new ArrayList<>();
        for (int i = 0; i < src.size(); i++) by.add(new ArrayList<>());
        for (double[] j : joins) node(by, (int) j[0], j[1]).link(node(by, (int) j[2], j[3]), j[4] * UNRECORDED);

        // Home: the point nearest it on each route that passes close enough.
        PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.dist, b.dist));
        double[] o = new double[2];
        for (int r = 0; r < src.size(); r++) {
            Route route = src.get(r).route;
            route.project(hx, hy, hz, 0, route.length, o);
            if (o[1] > HOME_REACH) continue;
            Node g = node(by, r, o[0]);
            g.dist = 0;
            open.add(g);
        }
        for (List<Node> l : by) {
            l.sort((a, b) -> Double.compare(a.arc, b.arc));
            for (int i = 1; i < l.size(); i++) l.get(i - 1).link(l.get(i), l.get(i).arc - l.get(i - 1).arc);
        }
        while (!open.isEmpty()) {
            Node n = open.poll();
            for (int i = 0; i < n.links.size(); i++) {
                Node m = n.links.get(i);
                double d = n.dist + n.costs.get(i);
                if (d < m.dist) { open.remove(m); m.dist = d; m.prev = n; open.add(m); }
            }
        }

        // Where to start: every route in range, every way off it towards home.
        double best = Double.MAX_VALUE, bestArc = 0, closest = Double.MAX_VALUE;
        Node first = null;
        boolean anyNear = false;
        for (int r = 0; r < src.size(); r++) {
            Route route = src.get(r).route;
            route.project(px, py, pz, 0, route.length, o);
            double off = o[1], arc = o[0];
            if (off <= near) anyNear = true;
            for (Node n : by.get(r)) {
                if (n.dist == Double.MAX_VALUE) continue;
                closest = Math.min(closest, off);
                if (off > near) continue;
                double total = off * UNRECORDED + Math.abs(arc - n.arc) + n.dist;
                if (total < best) { best = total; bestArc = arc; first = n; }
            }
        }
        if (first == null) {
            p.nearest = closest;
            p.kind = closest < Double.MAX_VALUE && !anyNear ? Kind.OUT_OF_RANGE : Kind.NOT_CONNECTED;
            return p;
        }

        // Walk it, in legs along one route each.
        List<Route> pieces = new ArrayList<>();
        double at = 0;
        int route = first.route;
        double from = bestArc, to = first.arc;
        for (Node n = first; n != null; n = n.prev) {
            if (n.route == route) { to = n.arc; continue; }
            at = addLeg(p, src.get(route), from, to, pieces, at);
            route = n.route; from = n.arc; to = n.arc;
        }
        at = addLeg(p, src.get(route), from, to, pieces, at);
        if (pieces.isEmpty() || at < AT_HOME) { p.kind = Kind.AT_HOME; return p; }
        p.line = Route.stitch(pieces);
        p.kind = Kind.OK;
        return p;
    }

    private static double addLeg(HomePlan p, Source s, double from, double to, List<Route> pieces, double at) {
        if (Math.abs(to - from) < 0.5) return at;
        boolean back = to < from;
        Route d = s.route.travelled(back);
        Route piece = back ? d.slice(s.route.length - from, s.route.length - to) : d.slice(from, to);
        if (!pieces.isEmpty()) {
            Route prev = pieces.get(pieces.size() - 1);
            int e = prev.size() - 1;
            at += Math.hypot(piece.x[0] - prev.x[e], piece.z[0] - prev.z[e]);
        }
        p.legs.add(new Leg(at, s.name));
        pieces.add(piece);
        return at + piece.length;
    }

    /** Worked cases, run once at start-up: null when right, otherwise what went wrong. */
    static String selfCheck() {
        Route a = line(0, 0, 100, 0, 64), b = line(100, 10, 100, 110, 64), c = line(60, 110, 100, 110, 64);
        Route far = line(0, 300, 100, 300, 64), under = line(100, 8, 100, 40, 90);
        List<Source> s = List.of(new Source("A", a), new Source("B", b), new Source("C", c));
        // A forward, across to B, then C backward to Home at its far end
        HomePlan p = plan(s, joins(s), 60, 64, 110, 5, 64, 3, 32);
        if (p.kind != Kind.OK || p.legs.size() != 3 || !"A".equals(p.legs.get(0).name()) || !"C".equals(p.legs.get(2).name())) return "chain " + p.kind + " legs " + p.legs.size();
        if (Math.abs(p.line.length - (95 + 10 + 100 + 40)) > 3) return "chain length " + p.line.length;
        double[] end = p.line.at(p.line.length);
        if (Math.hypot(end[0] - 60, end[2] - 110) > 1) return "chain end";
        // Too far from everything that leads home, a route near that doesn't connect, already there, a road under a bridge
        p = plan(s, joins(s), 60, 64, 110, 5, 64, 200, 32);
        if (p.kind != Kind.OUT_OF_RANGE || p.nearest < 80 || p.nearest > 110) return "range " + p.kind + " " + p.nearest;
        List<Source> s2 = List.of(new Source("A", a), new Source("F", far));
        p = plan(s2, joins(s2), 0, 64, 0, 50, 64, 300, 32);
        if (p.kind != Kind.NOT_CONNECTED) return "connected " + p.kind;
        p = plan(s, joins(s), 60, 64, 110, 61, 64, 111, 32);
        if (p.kind != Kind.AT_HOME) return "home " + p.kind;
        List<Source> s3 = List.of(new Source("A", a), new Source("U", under));
        if (!joins(s3).isEmpty()) return "height";
        // The shorter way wins over the route that's nearest
        Route shortWay = line(20, 10, 90, 10, 64), longWay = line(20, 0, 20, -500, 64), longBack = line(20, -500, 90, -500, 64), longHome = line(90, -500, 90, 0, 64);
        List<Source> s4 = List.of(new Source("L", longWay), new Source("L2", longBack), new Source("L3", longHome), new Source("S", shortWay));
        p = plan(s4, joins(s4), 90, 64, 10, 20, 64, 0, 32);
        if (p.kind != Kind.OK || p.line.length > 120) return "shortest " + p.kind + " " + (p.line == null ? 0 : p.line.length);
        // Standing on A: the route under you beats one that''s a little shorter but 29 blocks over unrecorded ground (1b''s H5)
        Route here = line(0, 0, 100, 0, 64), over = line(50, 29, 100, 29, 64);
        List<Source> s5 = List.of(new Source("Here", here), new Source("Over", over));
        p = plan(s5, joins(s5), 100, 64, 14, 40, 64, 0, 32);
        if (p.kind != Kind.OK || !"Here".equals(p.legs.get(0).name())) return "unrecorded " + p.kind + " " + (p.legs.isEmpty() ? "" : p.legs.get(0).name());        return null;
    }

    private static Route line(double x0, double z0, double x1, double z1, double y) {
        int n = 11;
        double[] x = new double[n], yy = new double[n], z = new double[n];
        for (int i = 0; i < n; i++) { x[i] = x0 + (x1 - x0) * i / 10; yy[i] = y; z[i] = z0 + (z1 - z0) * i / 10; }
        return new Route(x, yy, z, new byte[n]);
    }
}
