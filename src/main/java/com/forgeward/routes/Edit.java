package com.forgeward.routes;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A stretch is held by its two end positions, not by arc, so a learned line that moves keeps its stretches where the player put
 * them: each end is found again by projecting it onto the line in hand. - Stops, colour, hide per viewer, history (the last
 * HISTORY saved versions; the recording is kept apart, Store.Saved.orig), the player's own line (the last line they recorded or
 * edited: drift is the line in hand against it), and world-change marks. - No-go areas: a rectangle or a circle in one
 * dimension, scoped "all" (every route of its owner there) or to one route.
 */
public final class Edit {
    private Edit() {}

    /**
     * 1.4.11: every change is kept, each one undoable in turn, up to HISTORY versions or HISTORY_BYTES of lines per route,
     * whichever comes first (the oldest go). The recording itself is kept apart (Store.Saved.orig), so "back to the recording"
     * always works. Was 10.
     */
    public static final int HISTORY = 100;
    public static final int HISTORY_BYTES = 96 * 1024;
    public static final String WALK = "walk", NORMAL = "normal", FULL = "full";

    public static final class Stretch {
        public double[] from, to;          // positions {x, y, z}; the first stretch's from and the last's to are the route's ends
        public String corridor = Net.TRAIL;
        public String gait = NORMAL;
        public boolean learn;

        CompoundTag save() {
            CompoundTag t = new CompoundTag();
            put(t, "from", from); put(t, "to", to);
            t.putString("corridor", corridor); t.putString("gait", gait); t.putBoolean("learn", learn);
            return t;
        }
        static Stretch load(CompoundTag t) {
            Stretch s = new Stretch();
            s.from = get(t, "from"); s.to = get(t, "to");
            s.corridor = Net.WIDE.equals(t.getString("corridor")) ? Net.WIDE : Net.TRAIL;
            String g = t.getString("gait"); s.gait = WALK.equals(g) || FULL.equals(g) ? g : NORMAL;
            s.learn = t.getBoolean("learn");
            return s;
        }
        Stretch copy() { Stretch s = new Stretch(); s.from = from.clone(); s.to = to.clone(); s.corridor = corridor; s.gait = gait; s.learn = learn; return s; }
    }

    public static final class Stop {
        public double[] at;
        public int waitTicks;
        CompoundTag save() { CompoundTag t = new CompoundTag(); put(t, "at", at); t.putInt("wait", waitTicks); return t; }
        static Stop load(CompoundTag t) { Stop s = new Stop(); s.at = get(t, "at"); s.waitTicks = t.getInt("wait"); return s; }
        Stop copy() { Stop s = new Stop(); s.at = at.clone(); s.waitTicks = waitTicks; return s; }
    }

    /** One saved version: the line, its stretches and stops, when, and what made it ("recorded", "edit: re-plan", "learned", "roll back to 3"). */
    public static final class Version {
        public long time;
        public String note = "";
        public byte[] data = new byte[0];
        public final List<Stretch> stretches = new ArrayList<>();
        public final List<Stop> stops = new ArrayList<>();
        CompoundTag save() {
            CompoundTag t = new CompoundTag();
            t.putLong("time", time); t.putString("note", note); t.putByteArray("data", data);
            ListTag a = new ListTag(); for (Stretch s : stretches) a.add(s.save()); t.put("stretches", a);
            ListTag b = new ListTag(); for (Stop s : stops) b.add(s.save()); t.put("stops", b);
            return t;
        }
        static Version load(CompoundTag t) {
            Version v = new Version();
            v.time = t.getLong("time"); v.note = t.getString("note"); v.data = t.getByteArray("data");
            ListTag a = t.getList("stretches", Tag.TAG_COMPOUND); for (int i = 0; i < a.size(); i++) v.stretches.add(Stretch.load(a.getCompound(i)));
            ListTag b = t.getList("stops", Tag.TAG_COMPOUND); for (int i = 0; i < b.size(); i++) v.stops.add(Stop.load(b.getCompound(i)));
            return v;
        }
    }

    /** A place a ride found the world changed under the route (a stuck spot, no way through): where, what was in the way, how, when. */
    public static final class Mark {
        public double[] at;
        public String block = "", what = "";
        public long time;
        CompoundTag save() { CompoundTag t = new CompoundTag(); put(t, "at", at); t.putString("block", block); t.putString("what", what); t.putLong("time", time); return t; }
        static Mark load(CompoundTag t) { Mark m = new Mark(); m.at = get(t, "at"); m.block = t.getString("block"); m.what = t.getString("what"); m.time = t.getLong("time"); return m; }
    }

    /** Everything a route carries besides its line (Store.Saved.meta). */
    public static final class Meta {
        public final List<Stretch> stretches = new ArrayList<>();
        public final List<Stop> stops = new ArrayList<>();
        public int colour = -1;                        // -1 = the default
        public final Set<UUID> hiddenBy = new HashSet<>();
        public final List<Version> history = new ArrayList<>();   // oldest first, at most HISTORY
        public byte[] own = new byte[0];              // the player's own line (recorded or edited); empty = the recording
        public final List<Mark> marks = new ArrayList<>();
        /** An optional tag: 1.4.2 never wrote it and ignores it, so no route is rewritten. */
        public UUID company;
        /** 1.4.9: what the route does on arrival (Net.ARRIVALS), or null for Net.ARRIVE_POST, today's. Optional tag: 1.4.8 ignores it. */
        public String arrival;

        public String arrival() { return arrival == null ? Net.ARRIVE_POST : arrival; }

        public CompoundTag save() {
            CompoundTag t = new CompoundTag();
            t.putInt("v", 3);
            ListTag a = new ListTag(); for (Stretch s : stretches) a.add(s.save()); t.put("stretches", a);
            ListTag b = new ListTag(); for (Stop s : stops) b.add(s.save()); t.put("stops", b);
            t.putInt("colour", colour);
            ListTag h = new ListTag(); for (UUID u : hiddenBy) { CompoundTag c = new CompoundTag(); c.putUUID("u", u); h.add(c); } t.put("hidden", h);
            ListTag v = new ListTag(); for (Version x : history) v.add(x.save()); t.put("history", v);
            t.putByteArray("own", own);
            ListTag m = new ListTag(); for (Mark x : marks) m.add(x.save()); t.put("marks", m);
            if (company != null) t.putUUID("company", company);
            if (arrival != null) t.putString("arrival", arrival);
            return t;
        }

        public static Meta load(CompoundTag t) {
            Meta m = new Meta();
            ListTag a = t.getList("stretches", Tag.TAG_COMPOUND); for (int i = 0; i < a.size(); i++) m.stretches.add(Stretch.load(a.getCompound(i)));
            ListTag b = t.getList("stops", Tag.TAG_COMPOUND); for (int i = 0; i < b.size(); i++) m.stops.add(Stop.load(b.getCompound(i)));
            m.colour = t.contains("colour") ? t.getInt("colour") : -1;
            ListTag h = t.getList("hidden", Tag.TAG_COMPOUND); for (int i = 0; i < h.size(); i++) m.hiddenBy.add(h.getCompound(i).getUUID("u"));
            ListTag v = t.getList("history", Tag.TAG_COMPOUND); for (int i = 0; i < v.size(); i++) m.history.add(Version.load(v.getCompound(i)));
            m.own = t.getByteArray("own");
            ListTag k = t.getList("marks", Tag.TAG_COMPOUND); for (int i = 0; i < k.size(); i++) m.marks.add(Mark.load(k.getCompound(i)));
            if (t.hasUUID("company")) m.company = t.getUUID("company");
            String arrive = t.getString("arrival");
            if (Net.ARRIVALS.contains(arrive) && !Net.ARRIVE_POST.equals(arrive)) m.arrival = arrive;
            return m;
        }

        /** v2 to v3: one stretch over the whole line, ridden as 1.3 rides it (one width: Wide), locked for a Trail route and learning for a Wide one, normal gait. */
        public static Meta upgrade(Route line, String mode) {
            Meta m = new Meta();
            Stretch s = new Stretch();
            s.from = line.at(0); s.to = line.at(line.length);
            s.corridor = Net.WIDE; s.learn = Net.WIDE.equals(mode);   // eab-1a: a Trail corridor holds the line narrowly now; 1.3 rode every route one width
            m.stretches.add(s);
            return m;
        }

        /** Keep the version the line had before a change; the oldest goes past HISTORY. */
        public void push(String note, byte[] data, long now) {
            Version v = new Version();
            v.time = now; v.note = note; v.data = data;
            for (Stretch s : stretches) v.stretches.add(s.copy());
            for (Stop s : stops) v.stops.add(s.copy());
            history.add(v);
            int bytes = 0;
            for (Version x : history) bytes += x.data.length;
            while (history.size() > HISTORY || history.size() > 1 && bytes > HISTORY_BYTES) bytes -= history.remove(0).data.length;
        }
    }

    /** A stretch's arc range on this line: its ends projected on (each near the last, so a line that doubles back keeps its order). */
    public static double[][] arcs(Meta m, Route line) {
        double[][] out = new double[m.stretches.size()][2];
        double[] o = new double[2];
        double from = 0;
        for (int i = 0; i < m.stretches.size(); i++) {
            Stretch s = m.stretches.get(i);
            double a0 = i == 0 ? 0 : from;
            double a1;
            if (i == m.stretches.size() - 1) a1 = line.length;
            else { line.project(s.to[0], s.to[1], s.to[2], a0, line.length, o); a1 = Math.max(a0, o[0]); }
            out[i][0] = a0; out[i][1] = a1; from = a1;
        }
        return out;
    }

    /** As arcs, on the line a ride travels: reversed (toward the route's start), the stretches come in the other order with their ends swapped. */
    public static double[][] arcsOn(Meta m, Route travelled, boolean reverse, List<Stretch> order) {
        order.clear();
        if (!reverse) { order.addAll(m.stretches); return arcs(m, travelled); }
        Meta r = new Meta();
        for (int i = m.stretches.size() - 1; i >= 0; i--) { Stretch s = m.stretches.get(i).copy(); double[] t = s.from; s.from = s.to; s.to = t; r.stretches.add(s); }
        order.addAll(r.stretches);
        return arcs(r, travelled);
    }

    /** Each stop's arc on the line in hand, in order along it: {arc, wait ticks}. */
    public static double[][] stopArcs(Meta m, Route line) {
        double[][] out = new double[m.stops.size()][2];
        double[] o = new double[2];
        for (int i = 0; i < m.stops.size(); i++) { Stop s = m.stops.get(i); line.project(s.at[0], s.at[1], s.at[2], 0, line.length, o); out[i][0] = o[0]; out[i][1] = s.waitTicks; }
        java.util.Arrays.sort(out, (a, b) -> Double.compare(a[0], b[0]));
        return out;
    }

    /** 1.4.14 free cuts per leg: may a ride take a cut through this stretch? A Wide stretch that learns; a locked or Trail one keeps its line. */
    public static boolean cutsThrough(Stretch s) { return Net.WIDE.equals(s.corridor) && s.learn; }

    /**
     * 1.4.14 free cuts per leg. The rest of a ride, from the horse's arc to the far end, split at every stop and wherever the
     * stretches change between cutting and keeping their line. Each leg is {a0, a1, 1 = may cut / 0 = keeps its line}, in
     * forward arcs on this line, in the order ridden (a0 = the end the horse comes from). With no stretches the whole line may
     * cut (the caller has already checked the route is Wide).
     */
    public static List<double[]> cutLegs(Meta m, Route line, double fromArc, boolean toStart) {
        double lo = toStart ? 0 : fromArc, hi = toStart ? fromArc : line.length;
        double[][] st = m.stretches.isEmpty() ? new double[0][] : arcs(m, line);
        java.util.TreeSet<Double> at = new java.util.TreeSet<>();
        for (double[] s : stopArcs(m, line)) if (s[0] > lo + 1 && s[0] < hi - 1) at.add(s[0]);
        for (int i = 0; i + 1 < st.length; i++) {
            double a = st[i][1];
            if (a > lo + 1 && a < hi - 1 && cutsThrough(m.stretches.get(i)) != cutsThrough(m.stretches.get(i + 1))) at.add(a);
        }
        at.add(hi);
        List<double[]> out = new ArrayList<>();
        double a = lo;
        for (double b : at) {
            if (b - a > 1e-6) {
                double mid = (a + b) / 2;
                boolean free = st.length == 0 || cutsThrough(m.stretches.get(Math.max(0, stretchAt(st, mid))));
                out.add(new double[] {a, b, free ? 1 : 0});
            }
            a = b;
        }
        if (toStart) {
            java.util.Collections.reverse(out);
            for (double[] l : out) { double t = l[0]; l[0] = l[1]; l[1] = t; }
        }
        return out;
    }

    /** Which stretch holds this arc (-1 when there are none). */
    public static int stretchAt(double[][] arcs, double arc) {
        for (int i = 0; i < arcs.length; i++) if (arc <= arcs[i][1] + 1e-6) return i;
        return arcs.length - 1;
    }

    /** Drift per stretch: the line in hand against the player's own line, {max off, mean off} along each stretch, sampled each block. */
    public static double[][] drift(Meta m, Route line, Route own) {
        double[][] ar = arcs(m, line), out = new double[ar.length][2];
        double[] o = new double[2];
        for (int i = 0; i < ar.length; i++) {
            double max = 0, sum = 0; int n = 0;
            for (double a = ar[i][0]; a <= ar[i][1] + 1e-6; a += 1) {
                double[] p = line.at(a);
                own.project(p[0], p[1], p[2], 0, own.length, o);
                max = Math.max(max, o[1]); sum += o[1]; n++;
            }
            out[i][0] = max; out[i][1] = n == 0 ? 0 : sum / n;
        }
        return out;
    }

    /** Startup self-check: a v2 route upgrades to one stretch, survives a save and load, its arcs span the line, it drifts 0 from itself, history caps. */
    public static String selfCheck() {
        double[] x = new double[65], y = new double[65], z = new double[65];
        for (int i = 0; i <= 64; i++) { x[i] = i; y[i] = 64; z[i] = 0.5; }
        Route r = new Route(x, y, z, new byte[65]);
        Meta m = Meta.upgrade(r, Net.WIDE);
        if (m.stretches.size() != 1 || !m.stretches.get(0).learn || !Net.WIDE.equals(m.stretches.get(0).corridor)) return "upgrade: not one learning Wide stretch";
        Meta t = Meta.upgrade(r, Net.TRAIL);
        if (t.stretches.get(0).learn || !Net.WIDE.equals(t.stretches.get(0).corridor)) return "upgrade: a Trail route should be one locked stretch ridden Wide";
        for (int i = 0; i < HISTORY + 3; i++) m.push("t" + i, r.encode(), i);
        Meta back = Meta.load(m.save());
        if (back.stretches.size() != 1 || back.history.size() != HISTORY) return "save and load: " + back.stretches.size() + " stretches, history " + back.history.size();
        double[][] a = arcs(back, r);
        if (Math.abs(a[0][0]) > 1e-6 || Math.abs(a[0][1] - r.length) > 1e-6) return "arcs: " + a[0][0] + "-" + a[0][1];
        if (drift(back, r, r)[0][0] > 1e-6) return "drift: a line drifts from itself";
        Area ar = new Area(); ar.x0 = 10; ar.z0 = -2; ar.x1 = 12; ar.z1 = 2;
        if (!ar.holds(11, 0) || ar.holds(13, 0)) return "area: rect holds wrong";
        return null;
    }

    // ---- no-go areas ----

    public static final class Area {
        public String id = "", dim = "", scope = "all";   // scope: "all" or one route's id
        public boolean circle;
        /** Not stored: the Store's map key is the owner. Empty from a 1.4.2 server = the player's own. */
        public String key = "";
        public int x0, z0, x1, z1;                         // a rectangle, inclusive block columns
        public double cx, cz, r;                           // a circle
        public boolean holds(int x, int z) {
            if (circle) { double dx = x + 0.5 - cx, dz = z + 0.5 - cz; return dx * dx + dz * dz <= r * r; }
            return x >= Math.min(x0, x1) && x <= Math.max(x0, x1) && z >= Math.min(z0, z1) && z <= Math.max(z0, z1);
        }
        public boolean appliesTo(String routeId) { return "all".equals(scope) || scope.equals(routeId); }
        public String describe() {
            return id + " " + (circle ? String.format(java.util.Locale.ROOT, "circle r %.1f", r) : "rect " + (Math.abs(x1 - x0) + 1) + " x " + (Math.abs(z1 - z0) + 1)) + ", scope " + scope;
        }
        public CompoundTag save() {
            CompoundTag t = new CompoundTag();
            t.putString("id", id); t.putString("dim", dim); t.putString("scope", scope); t.putBoolean("circle", circle);
            t.putIntArray("rect", new int[] {x0, z0, x1, z1});
            t.putDouble("cx", cx); t.putDouble("cz", cz); t.putDouble("r", r);
            return t;
        }
        public static Area load(CompoundTag t) {
            Area a = new Area();
            a.id = t.getString("id"); a.dim = t.getString("dim"); a.scope = t.getString("scope"); a.circle = t.getBoolean("circle");
            int[] q = t.getIntArray("rect"); if (q.length == 4) { a.x0 = q[0]; a.z0 = q[1]; a.x1 = q[2]; a.z1 = q[3]; }
            a.cx = t.getDouble("cx"); a.cz = t.getDouble("cz"); a.r = t.getDouble("r");
            a.key = t.getString("key");
            return a;
        }
        /** As sent to a client: the stored tag plus its owner key. */
        public CompoundTag sendTag(String key) { CompoundTag t = save(); t.putString("key", key); return t; }
    }

    /** The areas one ride or plan must keep out of (immutable once made; read from any thread). */
    public static final class Areas {
        public static final Areas NONE = new Areas(List.of());
        public final List<Area> list;
        public final Set<Long> unseen;
        public Areas(List<Area> list) { this(list, Set.of()); }
        public Areas(List<Area> list, Set<Long> unseen) { this.list = List.copyOf(list); this.unseen = Set.copyOf(unseen); }
        public boolean holds(int x, int z) {
            for (Area a : list) if (a.holds(x, z)) return true;
            return !unseen.isEmpty() && unseen.contains(net.minecraft.world.level.ChunkPos.asLong(x >> 4, z >> 4));
        }
        public boolean isEmpty() { return list.isEmpty() && unseen.isEmpty(); }
        public Areas withUnseen(Set<Long> u) { return u.isEmpty() ? this : new Areas(list, u); }
    }

    private static void put(CompoundTag t, String k, double[] p) { ListTag l = new ListTag(); for (double d : p) l.add(net.minecraft.nbt.DoubleTag.valueOf(d)); t.put(k, l); }
    private static double[] get(CompoundTag t, String k) {
        ListTag l = t.getList(k, Tag.TAG_DOUBLE);
        double[] p = new double[3];
        for (int i = 0; i < Math.min(3, l.size()); i++) p[i] = l.getDouble(i);
        return p;
    }
}
