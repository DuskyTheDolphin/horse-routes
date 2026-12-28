package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Every answer is one line of words and numbers, never a position. Everything that changes a route keeps the version before it
 * (Edit.Meta.push). - no-go areas: add (rect or circle, scope all or one route), list, remove; - history, roll back, drift (the
 * line in hand against the player's own line, per stretch); - the rideability check of a stretch, with the nearest rideable line
 * when it fails; - set a stretch's line (the table's drag), and re-plan a stretch (the planner draws it): both checked, refused
 * when unrideable, and saved with the player's lock-or-learn choice for that stretch.
 */
public final class EditOps {
    private EditOps() {}

    /** The strict check: the drawn line itself, a horse's sway either side. */
    public static final double CHECK_HALF = 1.5;
    /** The nearest rideable line is looked for this far either side (the route width). */
    public static final double SUGGEST_HALF = 16;

    /** The player's own route by id or name; 1.4.3: else anyone's route by its id, if this player may edit it. */
    public static Store.Saved find(ServerPlayer p, String nameOrId) {
        Store s = Store.get(p.server);
        for (Store.Saved e : s.of(p.getUUID())) if (e.id.equals(nameOrId) || e.name.equalsIgnoreCase(nameOrId)) return e;
        Store.Saved e = s.byId(nameOrId);
        return e != null && RouteEditApi.canEdit(p, e) ? e : null;
    }

    /** 1.4.3: whose list the route is kept in (the editor may be a partner). */
    static java.util.UUID owner(ServerPlayer p, Store.Saved e) { java.util.UUID o = Store.get(p.server).ownerOf(e); return o == null ? p.getUUID() : o; }

    /** A route of this owner with this name, other than skip. */
    static boolean nameTaken(ServerPlayer p, java.util.UUID owner, String name, Store.Saved skip) {
        for (Store.Saved x : Store.get(p.server).of(owner)) if (x != skip && x.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static String fmt(double d) { return String.format(Locale.ROOT, "%.1f", d); }

    // ---- read ----

    public static String meta(ServerPlayer p, String name) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        Route line = Route.decode(e.data);
        if (line == null) return "bad line";
        double[][] ar = Edit.arcs(e.meta, line);
        StringBuilder b = new StringBuilder("stretches " + e.meta.stretches.size() + " [");
        for (int i = 0; i < ar.length; i++) {
            Edit.Stretch s = e.meta.stretches.get(i);
            b.append(i == 0 ? "" : "; ").append(fmt(ar[i][0])).append("-").append(fmt(ar[i][1])).append(" ").append(s.corridor).append(" ").append(s.gait).append(s.learn ? " learn" : " lock");
        }
        b.append("], length ").append(fmt(line.length)).append(", stops ").append(e.meta.stops.size()).append(", history ").append(e.meta.history.size())
                .append(", marks ").append(e.meta.marks.size()).append(", colour ").append(e.meta.colour).append(", hidden by ").append(e.meta.hiddenBy.size()).append(", mode ").append(e.mode);
        return b.toString();
    }

    public static String history(ServerPlayer p, String name) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        StringBuilder b = new StringBuilder("history " + e.meta.history.size());
        for (int i = e.meta.history.size() - 1, n = 1; i >= 0; i--, n++) {
            Edit.Version v = e.meta.history.get(i);
            Route r = Route.decode(v.data);
            b.append(n == 1 ? ": " : "; ").append(n).append(" ").append(v.note).append(" (").append(r == null ? "?" : fmt(r.length)).append(" blocks, ").append(v.stretches.size()).append(" stretches)");
        }
        return b.toString();
    }

    /** Drift per stretch, {max, mean} off the player's own line (the last line they recorded or edited). */
    public static String drift(ServerPlayer p, String name) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        Route line = Route.decode(e.data), own = Route.decode(e.meta.own.length > 0 ? e.meta.own : e.recording());
        if (line == null || own == null) return "bad line";
        double[][] d = Edit.drift(e.meta, line, own);
        StringBuilder b = new StringBuilder("drift " + d.length + " stretches");
        double worst = 0;
        for (int i = 0; i < d.length; i++) { b.append(i == 0 ? ": " : "; ").append(fmt(d[i][0])).append(" max, ").append(fmt(d[i][1])).append(" mean"); worst = Math.max(worst, d[i][0]); }
        return b.append(", worst ").append(fmt(worst)).toString();
    }

    // ---- no-go areas ----

    public static String nogoAdd(ServerPlayer p, boolean circle, double a, double b, double c, double d, String scope) {
        return nogoAdd(p, null, circle, a, b, c, d, scope);
    }

    public static String nogoAdd(ServerPlayer p, java.util.UUID company, boolean circle, double a, double b, double c, double d, String scope) {
        Store s = Store.get(p.server);
        String sc = "all";
        String key = p.getUUID().toString();
        if (company != null) { if (!RouteEditApi.isPartner(p, company)) return "not a partner of that company"; key = company.toString(); }
        if (!"all".equals(scope)) { Store.Saved e = find(p, scope); if (e == null) return "no such route for the scope"; sc = e.id; key = Store.areaKey(owner(p, e), e); }
        Edit.Area ar = new Edit.Area();
        ar.id = "a" + Long.toString(System.nanoTime() & 0xffffffL, 36);
        ar.dim = p.level().dimension().location().toString();
        ar.scope = sc; ar.circle = circle;
        if (circle) { ar.cx = a; ar.cz = b; ar.r = c; } else { ar.x0 = Mth.floor(a); ar.z0 = Mth.floor(b); ar.x1 = Mth.floor(c); ar.z1 = Mth.floor(d); }
        s.areasOf(key).add(ar);
        s.setDirty();
        Routes.sendAreas(p, s);
        boolean co = !key.equals(p.getUUID().toString());
        Routes.LOG.info("[forgeward_routes] no-go area added for {}{}: {}", p.getGameProfile().getName(), co ? " (a company's)" : "", ar.describe());
        return "nogo added " + ar.describe() + (co ? ", company" : ", own");
    }

    public static String nogoList(ServerPlayer p) { return nogoList(p, null); }

    public static String nogoList(ServerPlayer p, java.util.UUID company) {
        if (company != null && !RouteEditApi.isPartner(p, company)) return "not a partner of that company";
        List<Edit.Area> l = Store.get(p.server).areasOf(company != null ? company.toString() : p.getUUID().toString());
        StringBuilder b = new StringBuilder("nogo " + l.size());
        for (int i = 0; i < l.size(); i++) b.append(i == 0 ? ": " : "; ").append(l.get(i).describe());
        return b.toString();
    }

    public static String nogoRemove(ServerPlayer p, String id) { return nogoRemove(p, null, id); }

    public static String nogoRemove(ServerPlayer p, java.util.UUID company, String id) {
        if (company != null && !RouteEditApi.isPartner(p, company)) return "not a partner of that company";
        Store s = Store.get(p.server);
        List<Edit.Area> l = s.areasOf(company != null ? company.toString() : p.getUUID().toString());
        int before = l.size();
        l.removeIf(a -> "all".equals(id) || a.id.equals(id));
        s.setDirty();
        Routes.sendAreas(p, s);
        return "nogo removed " + (before - l.size());
    }

    // ---- history ----

    /** Back to the n-th newest kept version (1 = the last change undone). The line it leaves is kept too, so a roll back can itself be undone. */
    public static String rollback(ServerPlayer p, String name, int n) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        if (!RouteEditApi.canEdit(p, e)) return "not yours to edit";
        int i = e.meta.history.size() - n;
        if (n < 1 || i < 0) return "no version " + n + " (history " + e.meta.history.size() + ")";
        Edit.Version v = e.meta.history.get(i);
        byte[] data = v.data;
        List<Edit.Stretch> st = new ArrayList<>(v.stretches);
        List<Edit.Stop> sp = new ArrayList<>(v.stops);
        e.meta.push("before: roll back to " + n, e.data, System.currentTimeMillis());
        e.data = data;
        e.meta.stretches.clear(); e.meta.stretches.addAll(st);
        e.meta.stops.clear(); e.meta.stops.addAll(sp);
        e.meta.own = data;
        e.prev = new byte[0]; e.bestF = 0; e.bestR = 0;
        saved(p, e, "rolled back to " + n + " (" + v.note + ")");
        return "rolled back to " + n + ": " + v.note + ", now " + meta(p, name);
    }

    private static void saved(ServerPlayer p, Store.Saved e, String what) {
        Store.get(p.server).setDirty();
        notifyOwner(p, e);
        RouteEditApi.changed(e);
        Routes.LOG.info("[forgeward_routes] edit for {} on \"{}\": {}", p.getGameProfile().getName(), e.name, what);
    }

    /** 1.4.3: the route's entry and meta go to its owner, if online (an editing partner's own list never gains it; the map syncs its own). */
    static void notifyOwner(ServerPlayer p, Store.Saved e) {
        ServerPlayer o = p.server.getPlayerList().getPlayer(owner(p, e));
        if (o == null) return;
        Routes.send(o, e.entry(false));
        Routes.sendMeta(o, e);
    }

    // ---- the rideability check, set line, re-plan ----

    /** What a walk of the planner along a stretch found. */
    public static final class Walk {
        public boolean ok;
        public double failArc = -1;
        public int[] whatAt;
        public String rule = "", block = "";
        public final List<Footing.Point> pts = new ArrayList<>();
        public double reached;
    }

    /** The horse a check is made for: the one the player rides, else a plain horse (jump 0.7, the weakest the routes plan for), or this jump. */
    static Footing.Horse horseFor(ServerPlayer p, double jump) {
        if (jump <= 0 && p.getVehicle() instanceof AbstractHorse h) return BlockCode.horse(h);
        return new Footing.Horse().withJump(jump > 0 ? jump : 0.7);
    }

    /**
     * Walks the planner along the line from a0 to a1 in a corridor of half either side, from where each plan ended. Runs off the server thread
     * on a copy of the blocks taken here; the areas are kept out of as a ride does.
     */
    static java.util.concurrent.CompletableFuture<Walk> walk(ServerLevel l, Route r, double a0, double a1, Footing.Horse h, double half, Edit.Areas areas, RouteEditApi.Who who) {
        double reach = half + 6, lo = 1e9, hi = -1e9, x0 = 1e9, x1 = -1e9, z0 = 1e9, z1 = -1e9;
        for (double a = a0; a <= a1 + 2; a += 2) {
            double[] q = r.at(Math.min(a, a1));
            x0 = Math.min(x0, q[0]); x1 = Math.max(x1, q[0]); z0 = Math.min(z0, q[2]); z1 = Math.max(z1, q[2]); lo = Math.min(lo, q[1]); hi = Math.max(hi, q[1]);
        }
        SnapshotProbe sp = new SnapshotProbe(l, Mth.floor(x0 - reach), Mth.floor(lo) - 12, Mth.floor(z0 - reach), Mth.floor(x1 + reach), Mth.floor(hi) + 16, Mth.floor(z1 + reach));
        Footing.Maker m = new Footing.Maker(sp);
        // 1.4.3: land not seen is kept out of as a no-go area is (snapshotted here, on the server thread), so no walk's line goes into it
        m.areas = areas.withUnseen(RouteEditApi.unseenIn(l, who, Mth.floor(x0 - reach), Mth.floor(z0 - reach), Mth.floor(x1 + reach), Mth.floor(z1 + reach)));
        return ServerFooting.run(() -> {
            Walk w = new Walk();
            double a = a0;
            double[] at = r.at(a0);
            boolean water = false;
            for (int guard = 0; guard < 400; guard++) {
                if (a >= a1 - 0.5) { w.ok = true; w.reached = a1; return w; }
                Footing.Ask ask = Footing.routeAsk(true);
                ask.half = half; ask.stray = 0; ask.ahead = Math.min(24, a1 - a);
                Footing.Plan pl = Footing.planBest(m, r, h, ask, at[0], at[1], at[2], water, a);
                if (pl.status != Footing.GO || pl.pts.isEmpty()) {
                    w.failArc = Math.max(a, pl.reachedArc); w.whatAt = pl.whatAt; w.rule = pl.rule == null ? "" : pl.rule; w.reached = a;
                    return w;
                }
                Footing.Point last = pl.pts.get(pl.pts.size() - 1);
                if (last.arc < a + 0.5) { w.failArc = a; w.whatAt = pl.whatAt; w.rule = "no progress"; w.reached = a; return w; }
                w.pts.addAll(pl.pts);
                a = last.arc; at = new double[] {last.x, last.floor, last.z}; water = last.water;
            }
            w.failArc = a; w.rule = "too many steps"; return w;
        });
    }

    /** A line through a walk's points (the feet's height), for a suggestion or a re-planned stretch. */
    static Route lineOf(List<Footing.Point> pts, double[] start, double[] end) {
        List<double[]> ps = new ArrayList<>();
        ps.add(start);
        double lx = start[0], lz = start[2];
        for (Footing.Point q : pts) {
            if (Math.hypot(q.x - lx, q.z - lz) < 0.9) continue;
            ps.add(new double[] {q.x, q.floor, q.z, q.water ? Route.F_WATER : 0});
            lx = q.x; lz = q.z;
        }
        ps.add(end);
        int n = ps.size();
        double[] x = new double[n], y = new double[n], z = new double[n];
        byte[] f = new byte[n];
        for (int i = 0; i < n; i++) { double[] q = ps.get(i); x[i] = q[0]; y[i] = q[1]; z[i] = q[2]; f[i] = q.length > 3 ? (byte) q[3] : 0; }
        return new Route(x, y, z, f).simplified(0.25);
    }

    static Edit.Areas areasFor(ServerPlayer p, Store.Saved e) { return Store.get(p.server).areasFor(Store.areaKey(owner(p, e), e), e.dim, e.id); }

    /** The check alone, on the route's current line between two arcs. */
    public static void check(ServerPlayer p, String name, double a0, double a1, double jump, Consumer<String> answer) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) { answer.accept("check: no such route"); return; }
        double b0 = Mth.clamp(Math.min(a0, a1), 0, line.length), b1 = Mth.clamp(Math.max(a0, a1), b0, line.length);
        checkLine(p, e, line, b0, b1, jump, c -> answer.accept("check " + (c.ok() ? "rideable" : "unrideable") + " " + c.why()));
    }

    /**
     * The check of c0..c1 of a candidate line for this route: 1.4.3, seen land first (the first chunk not seen is where red begins), then the
     * strict walk; when either fails, the wide walk for the nearest rideable line (over seen land, round no-go areas). Answers on the server
     * thread with a Check whose why is the line it always was ("from .. to .., N blocks, horse jump J" / "red at .. ; nearest rideable line ..").
     */
    static void checkLine(ServerPlayer p, Store.Saved e, Route line, double a0, double a1, double jump, Consumer<RouteEditApi.Check> v) {
        ServerLevel l = (ServerLevel) p.level();
        Footing.Horse h = horseFor(p, jump);
        Edit.Areas areas = areasFor(p, e);
        RouteEditApi.Who who = RouteEditApi.who(p, e);
        List<double[]> piece = RouteEditApi.points(line.slice(a0, a1));
        double unseen = RouteEditApi.firstUnseen(l, who, line, a0, a1);
        if (unseen >= 0) {
            unseenRefusals++;
            suggest(p, l, line, a0, a1, h, areas, who, "unseen", "red at " + fmt(unseen) + " (" + fmt(unseen - a0) + " in), land not seen, rule seen land only", unseen, piece, v);
            return;
        }
        walk(l, line, a0, a1, h, CHECK_HALF, areas, who).thenAccept(w -> p.server.execute(() -> {
            if (w.ok) {
                String why = "from " + fmt(a0) + " to " + fmt(a1) + ", " + fmt(a1 - a0) + " blocks, horse jump " + fmt(h.jumpPower);
                v.accept(new RouteEditApi.Check(true, "ok", why, why, -1, null, piece, List.of()));
                return;
            }
            String block = w.whatAt != null ? BuiltInRegistries.BLOCK.getKey(l.getBlockState(new BlockPos(w.whatAt[0], w.whatAt[1], w.whatAt[2])).getBlock()).toString()
                    : firstInTheWay(l, line, w.failArc);   // ea-1a EK2: a refusal names the real obstacle
            String red = "red at " + fmt(w.failArc) + " (" + fmt(w.failArc - a0) + " in), " + block + ", rule " + w.rule;
            suggest(p, l, line, a0, a1, h, areas, who, "unrideable", red, w.failArc, piece, v);
        }));
    }

    /** The wide walk for the nearest rideable line after a refusal: the Check carries red's start, the piece and the suggestion's points. */
    private static void suggest(ServerPlayer p, ServerLevel l, Route line, double a0, double a1, Footing.Horse h, Edit.Areas areas, RouteEditApi.Who who,
                                String reason, String red, double failArc, List<double[]> piece, Consumer<RouteEditApi.Check> v) {
        double[] at = line.at(Mth.clamp(failArc, a0, a1));
        walk(l, line, a0, a1, h, SUGGEST_HALF, areas, who).thenAccept(s -> p.server.execute(() -> {
            if (!s.ok) {
                String why = red + "; no rideable line within " + fmt(SUGGEST_HALF) + " either side";
                v.accept(new RouteEditApi.Check(false, reason, why, why, failArc - a0, at, piece, List.of()));
                return;
            }
            Route sug = lineOf(s.pts, line.at(a0), line.at(a1));
            double worst = 0; double[] o = new double[2];
            for (double a = 0; a <= sug.length; a += 1) { double[] q = sug.at(a); line.project(q[0], q[1], q[2], a0, a1, o); worst = Math.max(worst, o[1]); }
            lastSuggestion = sug;
            String why = red + "; nearest rideable line " + fmt(sug.length) + " blocks, up to " + fmt(worst) + " off";
            v.accept(new RouteEditApi.Check(false, reason, why, why, failArc - a0, at, piece, RouteEditApi.points(sug)));
        }));
    }

    /** 1.4.3 counts for the start-up and test lines: edits refused for land not seen, and check-only answers (nothing saved). */
    public static int unseenRefusals, checksOnly;

    /** The first solid block a horse would meet along the line from a little before this arc (body height over the line), or "nothing named". */
    static String firstInTheWay(ServerLevel l, Route line, double arc) {
        for (double a = Math.max(0, arc - 1); a <= Math.min(line.length, arc + 6); a += 0.5) {
            double[] q = line.at(a);
            for (int dy = 1; dy <= 3; dy++) {
                BlockPos pos = new BlockPos(Mth.floor(q[0]), Mth.floor(q[1]) + dy - 1, Mth.floor(q[2]));
                var st = l.getBlockState(pos);
                if (!st.getCollisionShape(l, pos).isEmpty()) return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString() + " " + fmt(a - arc) + " on";
            }
        }
        return "nothing named";
    }

    /** The last check's suggested line. */
    static volatile Route lastSuggestion;

    /** The table's drag: the stretch a0..a1 replaced by these points (x, z; the height is the ground's), checked, saved only if rideable. */
    public static void setLine(ServerPlayer p, String name, double a0, double a1, List<double[]> xz, boolean lock, Consumer<String> answer) {
        setLine(p, name, a0, a1, xz, lock, Net.TRAIL, "edit: drawn line", "setline", true, c -> answer.accept(c.text()));
    }

    /** 1.4.3: the table's drag checked only (nothing saved): the screen's red and its Save switch. */
    public static void checkSetLine(ServerPlayer p, String name, double a0, double a1, List<double[]> xz, Consumer<String> answer) {
        setLine(p, name, a0, a1, xz, false, Net.TRAIL, "edit: drawn line", "setline", false, c -> answer.accept(c.text()));
    }

    /** The answer's text for a check-only call or a save. */
    private static RouteEditApi.Check said(RouteEditApi.Check c, String text) {
        return new RouteEditApi.Check(c.ok(), c.reason(), c.why(), text, c.failIn(), c.failAt(), c.line(), c.suggestion());
    }

    /** Refused before any check: no such route, not this player's to edit. */
    private static boolean refusedUp(ServerPlayer p, String name, Store.Saved e, Route line, String op, Consumer<RouteEditApi.Check> answer) {
        // 1.4.3: a route that exists (by its id) but isn't this player's to edit is refused as such, not as missing
        if (e == null && Store.get(p.server).byId(name) != null) { answer.accept(RouteEditApi.Check.fail("not_allowed", op + ": not yours to edit")); return true; }
        if (line == null) { answer.accept(RouteEditApi.Check.fail("no_route", op + ": no such route")); return true; }
        if (!RouteEditApi.canEdit(p, e)) { answer.accept(RouteEditApi.Check.fail("not_allowed", op + ": not yours to edit")); return true; }
        return false;
    }

    /** A check-only answer: nothing saved. */
    private static void checked(String op, RouteEditApi.Check c, Consumer<RouteEditApi.Check> answer) {
        checksOnly++;
        answer.accept(said(c, op + " checked, " + (c.ok() ? "rideable, nothing saved: " : c.reason() + ", nothing saved: ") + c.why()));
    }

    /** corridor: the new stretch's corridor, or null for the one it was cut from. save false: check only (1.4.3), the same line built and checked. */
    static void setLine(ServerPlayer p, String name, double a0, double a1, List<double[]> xz, boolean lock, String corridor, String note, String op, boolean save, Consumer<RouteEditApi.Check> answer) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (refusedUp(p, name, e, line, op, answer)) return;
        if (a0 > a1) { double t = a0; a0 = a1; a1 = t; xz = new ArrayList<>(xz); java.util.Collections.reverse(xz); }   // 1.4.3: drawn the other way
        ServerLevel l = (ServerLevel) p.level();
        double b0 = Mth.clamp(a0, 0, line.length), b1 = Mth.clamp(a1, b0, line.length);
        int n = xz.size() + 2;
        double[] x = new double[n], y = new double[n], z = new double[n];
        double[] s0 = line.at(b0), s1 = line.at(b1);
        x[0] = s0[0]; y[0] = s0[1]; z[0] = s0[2];
        // ea-1a EK2: the drawn points took the heightmap's height, so a line drawn across a wall rode up onto its top and the check failed on its
        // corridor ("corridor edge or search cap", nothing named) where the check of the same span named the wall. A drawn line is drawn on the
        // route's own ground: each point takes the height of the stretch it replaces, at the same share of the way along; what's in the way is the
        // planner's to find.
        for (int i = 0; i < xz.size(); i++) {
            x[i + 1] = xz.get(i)[0]; z[i + 1] = xz.get(i)[1];
            y[i + 1] = line.at(b0 + (b1 - b0) * (i + 1) / (double) (xz.size() + 1))[1];
        }
        x[n - 1] = s1[0]; y[n - 1] = s1[1]; z[n - 1] = s1[2];
        Route piece = new Route(x, y, z, new byte[n]);
        Route cand = Route.stitch(List.of(line.slice(0, b0), piece, line.slice(b1, line.length)));
        double c0 = b0, c1 = b0 + piece.length;
        checkLine(p, e, cand, c0, c1, 0, c -> {
            if (!save) { checked(op, c, answer); return; }
            if (!c.ok()) { answer.accept(said(c, op + " refused: " + c.why())); return; }
            if (cand.encode().length > Route.MAX_BYTES) { answer.accept(said(RouteEditApi.Check.fail("too_long", op + " refused: the line is too long to keep"), op + " refused: the line is too long to keep")); return; }
            apply(p, e, line, b0, b1, cand, c0, c1, h -> { h.learn = !lock; if (corridor != null) h.corridor = corridor; return h; }, note + (lock ? ", locked" : ", learning") + (corridor == null ? "" : ", " + corridor));
            answer.accept(said(c, op + " saved, " + (lock ? "lock" : "learn") + ": " + c.why() + "; " + meta(p, e.id)));
        });
    }

    /** Re-plan between two points: the planner draws the stretch a0..a1 again (the route's width either side, round no-go areas). */
    public static void replan(ServerPlayer p, String name, double a0, double a1, boolean lock, Consumer<String> answer) {
        replan(p, name, a0, a1, lock, true, c -> answer.accept(c.text()));
    }

    /** 1.4.3: the re-plan checked only; its Check's line is the planner's stretch, for the screen's preview. */
    public static void checkReplan(ServerPlayer p, String name, double a0, double a1, Consumer<String> answer) {
        replan(p, name, a0, a1, false, false, c -> answer.accept(c.text()));
    }

    static void replan(ServerPlayer p, String name, double a0, double a1, boolean lock, boolean save, Consumer<RouteEditApi.Check> answer) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (refusedUp(p, name, e, line, "replan", answer)) return;
        ServerLevel l = (ServerLevel) p.level();
        double b0 = Mth.clamp(Math.min(a0, a1), 0, line.length), b1 = Mth.clamp(Math.max(a0, a1), b0, line.length);   // 1.4.3: either way round
        Footing.Horse h = horseFor(p, 0);
        walk(l, line, b0, b1, h, SUGGEST_HALF, areasFor(p, e), RouteEditApi.who(p, e)).thenAccept(w -> p.server.execute(() -> {
            if (!w.ok) {
                String why = "no rideable line within " + fmt(SUGGEST_HALF) + " either side, stopped at " + fmt(w.failArc);
                RouteEditApi.Check c = new RouteEditApi.Check(false, "unrideable", why, "", w.failArc - b0, line.at(Mth.clamp(w.failArc, b0, b1)), RouteEditApi.points(line.slice(b0, b1)), List.of());
                if (!save) { checked("replan", c, answer); return; }
                answer.accept(said(c, "replan refused: " + why));
                return;
            }
            Route piece = lineOf(w.pts, line.at(b0), line.at(b1));
            Route cand = Route.stitch(List.of(line.slice(0, b0), piece, line.slice(b1, line.length)));
            double c0 = b0, c1 = b0 + piece.length;
            checkLine(p, e, cand, c0, c1, 0, c -> {
                if (!save) { checked("replan", c, answer); return; }
                if (!c.ok()) { answer.accept(said(c, "replan refused: the planned line failed its check: " + c.why())); return; }
                if (cand.encode().length > Route.MAX_BYTES) { answer.accept(said(RouteEditApi.Check.fail("too_long", ""), "replan refused: the line is too long to keep")); return; }
                apply(p, e, line, b0, b1, cand, c0, c1, lock, "edit: re-plan");
                answer.accept(said(c, "replan saved, " + (lock ? "lock" : "learn") + ": " + fmt(piece.length) + " blocks for " + fmt(b1 - b0) + "; " + meta(p, e.id)));
            });
        }));
    }

    /**
     * Saves an edit: the old line kept in history, the new line in hand and as the player's own, and the stretches cut so a0..a1 (c0..c1 on the
     * new line) is one stretch with the player's lock-or-learn choice (the corridor and gait of the stretch it was cut from).
     */
    static void apply(ServerPlayer p, Store.Saved e, Route old, double a0, double a1, Route cand, double c0, double c1, boolean lock, String note) {
        apply(p, e, old, a0, a1, cand, c0, c1, h -> { h.learn = !lock; return h; }, note + (lock ? ", locked" : ", learning"));
    }

    /** As apply, with the stretch a0..a1 made by midOf from the stretch it was cut from (a copy). The line changes only when cand isn't old. */
    static void apply(ServerPlayer p, Store.Saved e, Route old, double a0, double a1, Route cand, double c0, double c1, java.util.function.UnaryOperator<Edit.Stretch> midOf, String note) {
        byte[] data = cand.encode();
        if (data.length > Route.MAX_BYTES) { Routes.LOG.info("[forgeward_routes] edit refused: the line is too long to keep"); return; }
        double[][] ar = Edit.arcs(e.meta, old);
        List<Edit.Stretch> out = new ArrayList<>();
        double[] start = cand.at(c0), end = cand.at(c1);
        Edit.Stretch host = null;
        for (int i = 0; i < ar.length; i++) {
            Edit.Stretch s = e.meta.stretches.get(i);
            if (ar[i][1] <= a0 + 1e-6) { out.add(s); continue; }                       // wholly before
            if (ar[i][0] >= a1 - 1e-6) { out.add(s); continue; }                       // wholly after (its from is set below)
            if (host == null) host = s;
            if (ar[i][0] < a0 - 1e-6) { Edit.Stretch head = s.copy(); head.to = start; out.add(head); }   // the part before
            if (ar[i][1] > a1 + 1e-6) { Edit.Stretch tail = s.copy(); tail.from = end; out.add(tail); }   // the part after
        }
        Edit.Stretch mid = midOf.apply(host == null ? new Edit.Stretch() : host.copy());
        mid.from = start; mid.to = end;
        out.add(mid);
        // in line order on the new line
        out.sort((s, t) -> Double.compare(projected(s.from, cand), projected(t.from, cand)));
        e.meta.push("before: " + note, e.data, System.currentTimeMillis());
        int cleared = cand != old ? clearMarks(e, old, a0, a1) : 0;
        if (cleared > 0) note = note + ", " + cleared + " marks cleared";
        if (cand != old) { e.data = data; e.meta.own = data; e.prev = new byte[0]; e.bestF = 0; e.bestR = 0; }
        e.meta.stretches.clear(); e.meta.stretches.addAll(out);
        saved(p, e, note + ", stretch " + fmt(c0) + "-" + fmt(c1));
    }

    public static String wipe(ServerPlayer p) {
        Store s = Store.get(p.server);
        List<Store.Saved> mine = s.of(p.getUUID());
        int n = mine.size();
        for (Store.Saved e : mine) Routes.send(p, new Net.Gone(e.id));
        mine.clear();
        s.areasOf(p.getUUID().toString()).clear();
        s.setDirty();
        Routes.sendAreas(p, s);
        return "wiped " + n + " routes";
    }

    public static final int MAX_MARKS = 16;

    /** A ride's mark ("x,y,z,block,what"): kept on the route unless one with the same what is already within 4 blocks; the newest MAX_MARKS. */
    static void mark(ServerPlayer p, Store.Saved e, String arg) {
        if (e == null) return;
        String[] a = arg.split(",", 5);
        if (a.length < 5) return;
        Edit.Mark m = new Edit.Mark();
        try { m.at = new double[] {Integer.parseInt(a[0]) + 0.5, Integer.parseInt(a[1]), Integer.parseInt(a[2]) + 0.5}; } catch (NumberFormatException x) { return; }
        m.block = a[3]; m.what = a[4]; m.time = System.currentTimeMillis();
        for (Edit.Mark o : e.meta.marks) if (o.what.equals(m.what) && Math.hypot(o.at[0] - m.at[0], o.at[2] - m.at[2]) < 4) return;
        e.meta.marks.add(m);
        while (e.meta.marks.size() > MAX_MARKS) e.meta.marks.remove(0);
        Store.get(p.server).setDirty();
        Routes.sendMeta(p, e);
        RouteEditApi.changed(e);   // 1.4.3: a stuck stretch shows red on the map
        Route line = Route.decode(e.data);
        double[] o = new double[2];
        if (line != null) line.project(m.at[0], m.at[1], m.at[2], 0, line.length, o);
        Routes.LOG.info("[forgeward_routes] world change marked on \"{}\": {} {} at {} along ({} marks)", e.name, m.what, m.block, fmt(o[0]), e.meta.marks.size());
    }

    public static String marks(ServerPlayer p, String name) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) return "no such route";
        StringBuilder b = new StringBuilder("marks " + e.meta.marks.size());
        double[] o = new double[2];
        for (int i = 0; i < e.meta.marks.size(); i++) {
            Edit.Mark m = e.meta.marks.get(i);
            line.project(m.at[0], m.at[1], m.at[2], 0, line.length, o);
            b.append(i == 0 ? ": " : "; ").append(m.what).append(" ").append(m.block).append(" at ").append(fmt(o[0]));
        }
        return b.toString();
    }

    /** Marks on a0..a1 of the line in hand (2 either side) go when that stretch is edited: it's been fixed or re-planned. */
    static int clearMarks(Store.Saved e, Route old, double a0, double a1) {
        double[] o = new double[2];
        int before = e.meta.marks.size();
        e.meta.marks.removeIf(m -> { old.project(m.at[0], m.at[1], m.at[2], 0, old.length, o); return o[0] >= a0 - 2 && o[0] <= a1 + 2; });
        return before - e.meta.marks.size();
    }

    /** Split at an arc: this route keeps 0..arc, a new route (newName) gets arc..end, each with its own stretches and stops. */
    public static String split(ServerPlayer p, String name, double arc, String newName) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) return "no such route";
        if (!RouteEditApi.canEdit(p, e)) return "not yours to edit";
        java.util.UUID owner = owner(p, e);
        if (nameTaken(p, owner, newName, null)) return "a route called " + newName + " already exists";
        Store s = Store.get(p.server);
        if (s.of(owner).size() >= Store.MAX_PER_PLAYER) return "full";
        double a = Mth.clamp(arc, 1, line.length - 1);
        if (a <= 1 || a >= line.length - 1) return "split too near an end";
        Route head = line.slice(0, a), tail = line.slice(a, line.length);
        double[] cut = line.at(a);
        double[][] ar = Edit.arcs(e.meta, line);
        List<Edit.Stretch> sh = new ArrayList<>(), st = new ArrayList<>();
        for (int i = 0; i < ar.length; i++) {
            Edit.Stretch x = e.meta.stretches.get(i);
            if (ar[i][1] <= a + 1e-6) sh.add(x.copy());
            else if (ar[i][0] >= a - 1e-6) st.add(x.copy());
            else { Edit.Stretch h1 = x.copy(); h1.to = cut; sh.add(h1); Edit.Stretch t1 = x.copy(); t1.from = cut; st.add(t1); }
        }
        double[] o = new double[2];
        List<Edit.Stop> ph = new ArrayList<>(), pt = new ArrayList<>();
        for (Edit.Stop x : e.meta.stops) { line.project(x.at[0], x.at[1], x.at[2], 0, line.length, o); (o[0] < a ? ph : pt).add(x); }
        e.meta.push("before: split at " + fmt(a), e.data, System.currentTimeMillis());
        e.data = head.encode(); e.meta.own = e.data; e.orig = new byte[0]; e.prev = new byte[0]; e.bestF = 0; e.bestR = 0;
        e.meta.stretches.clear(); e.meta.stretches.addAll(sh); e.meta.stops.clear(); e.meta.stops.addAll(ph);
        Store.Saved n = new Store.Saved();
        n.id = Routes.newId(); n.name = newName; n.by = e.by; n.dim = e.dim; n.data = tail.encode(); n.mode = e.mode;
        n.meta = new Edit.Meta(); n.meta.stretches.addAll(st); n.meta.stops.addAll(pt); n.meta.own = n.data; n.meta.colour = e.meta.colour;
        n.meta.company = e.meta.company;
        s.of(owner).add(n);
        saved(p, e, "split at " + fmt(a) + " into \"" + newName + "\"");
        notifyOwner(p, n);
        RouteEditApi.changed(n);
        return "split at " + fmt(a) + ": " + meta(p, e.id) + " | " + newName + ": " + meta(p, n.id);
    }

    public static final double JOIN_GAP = 8;

    /** Join b onto the end of a: ends within JOIN_GAP join straight; further, a re-planned connector (the planner, 16 either side). b goes. */
    public static void join(ServerPlayer p, String nameA, String nameB, Consumer<String> answer) {
        Store.Saved a = find(p, nameA), b = find(p, nameB);
        Route la = a == null ? null : Route.decode(a.data), lb = b == null ? null : Route.decode(b.data);
        if (la == null || lb == null || a == b) { answer.accept("join: no such routes"); return; }
        if (!RouteEditApi.canEdit(p, a) || !RouteEditApi.canEdit(p, b)) { answer.accept("join: not yours to edit"); return; }
        if (!owner(p, a).equals(owner(p, b)) || !java.util.Objects.equals(a.meta.company, b.meta.company)) { answer.accept("join: the two routes have different owners or companies"); return; }
        double[] ea = la.at(la.length), sb = lb.at(0), eb = lb.at(lb.length);
        if (Math.hypot(eb[0] - ea[0], eb[2] - ea[2]) < Math.hypot(sb[0] - ea[0], sb[2] - ea[2])) { lb = lb.reversed(); sb = lb.at(0); }   // b's nearer end first
        double gap = Math.hypot(sb[0] - ea[0], sb[2] - ea[2]);
        final Route fb = lb;
        final double[] fsb = sb;
        if (gap <= JOIN_GAP) { finishJoin(p, a, b, la, fb, null, gap, answer); return; }
        Route bridge = new Route(new double[] {ea[0], sb[0]}, new double[] {ea[1], sb[1]}, new double[] {ea[2], sb[2]}, new byte[2]);
        walk((ServerLevel) p.level(), bridge, 0, bridge.length, horseFor(p, 0), SUGGEST_HALF, areasFor(p, a), RouteEditApi.who(p, a)).thenAccept(w -> p.server.execute(() -> {
            if (!w.ok) { answer.accept("join refused: the ends are " + fmt(gap) + " apart and no rideable connector within " + fmt(SUGGEST_HALF) + " either side"); return; }
            finishJoin(p, a, b, la, fb, lineOf(w.pts, ea, fsb), gap, answer);
        }));
    }

    private static void finishJoin(ServerPlayer p, Store.Saved a, Store.Saved b, Route la, Route lb, Route bridge, double gap, Consumer<String> answer) {
        List<Route> pieces = new ArrayList<>(List.of(la));
        if (bridge != null) pieces.add(bridge);
        pieces.add(lb);
        Route joined = Route.stitch(pieces);
        byte[] data = joined.encode();
        if (data.length > Route.MAX_BYTES) { answer.accept("join refused: too long to keep"); return; }
        a.meta.push("before: join with " + b.name, a.data, System.currentTimeMillis());
        Edit.Stretch tail = b.meta.stretches.isEmpty() ? new Edit.Stretch() : b.meta.stretches.get(0).copy();
        if (!a.meta.stretches.isEmpty()) { Edit.Stretch last = a.meta.stretches.get(a.meta.stretches.size() - 1); last.to = la.at(la.length); }
        tail.from = la.at(la.length); tail.to = joined.at(joined.length);
        a.meta.stretches.add(tail);
        a.meta.stops.addAll(b.meta.stops);
        a.data = data; a.meta.own = data; a.orig = new byte[0]; a.prev = new byte[0]; a.bestF = 0; a.bestR = 0;
        java.util.UUID ob = owner(p, b);
        Store.get(p.server).of(ob).remove(b);
        ServerPlayer o = p.server.getPlayerList().getPlayer(ob);
        if (o != null) Routes.send(o, new Net.Gone(b.id));
        saved(p, a, "joined \"" + b.name + "\"" + (bridge == null ? "" : " with a re-planned connector"));
        answer.accept("join saved: " + fmt(gap) + " apart, " + (bridge == null ? "joined straight" : "a re-planned connector " + fmt(bridge.length) + " blocks") + "; " + meta(p, a.name));
    }

    /** Extend from one end along drawn points (x, z), checked; the new part is its own stretch with the lock-or-learn choice. */
    public static void extend(ServerPlayer p, String name, boolean atEnd, List<double[]> xz, boolean lock, Consumer<String> answer) {
        extend(p, name, atEnd, xz, lock, true, c -> answer.accept(c.text()));
    }

    /** 1.4.3: the extension checked only. */
    public static void checkExtend(ServerPlayer p, String name, boolean atEnd, List<double[]> xz, Consumer<String> answer) {
        extend(p, name, atEnd, xz, false, false, c -> answer.accept(c.text()));
    }

    static void extend(ServerPlayer p, String name, boolean atEnd, List<double[]> xz, boolean lock, boolean save, Consumer<RouteEditApi.Check> answer) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (refusedUp(p, name, e, xz.isEmpty() ? null : line, "extend", answer)) return;
        Route work = atEnd ? line : line.reversed();
        double[] end = work.at(work.length);
        int n = xz.size() + 1;
        double[] x = new double[n], y = new double[n], z = new double[n];
        x[0] = end[0]; y[0] = end[1]; z[0] = end[2];
        for (int i = 0; i < xz.size(); i++) { x[i + 1] = xz.get(i)[0]; z[i + 1] = xz.get(i)[1]; y[i + 1] = end[1]; }
        Route piece = new Route(x, y, z, new byte[n]);
        Route cand = Route.stitch(List.of(work, piece));
        double c0 = work.length, c1 = cand.length;
        checkLine(p, e, cand, c0, c1, 0, c -> {
            if (!save) { checked("extend", c, answer); return; }
            if (!c.ok()) { answer.accept(said(c, "extend refused: " + c.why())); return; }
            Route fin = atEnd ? cand : cand.reversed();
            if (fin.encode().length > Route.MAX_BYTES) { answer.accept(said(RouteEditApi.Check.fail("too_long", ""), "extend refused: the line is too long to keep")); return; }
            double f0 = atEnd ? c0 : 0, f1 = atEnd ? c1 : c1 - c0;
            Edit.Stretch ext = new Edit.Stretch(); ext.from = fin.at(f0); ext.to = fin.at(f1); ext.learn = !lock; ext.corridor = Net.TRAIL;   // drawn: ridden as drawn
            e.meta.push("before: extend", e.data, System.currentTimeMillis());
            if (!e.meta.stretches.isEmpty()) {
                if (atEnd) e.meta.stretches.get(e.meta.stretches.size() - 1).to = fin.at(f0); else e.meta.stretches.get(0).from = fin.at(f1);
            }
            if (atEnd) e.meta.stretches.add(ext); else e.meta.stretches.add(0, ext);
            byte[] data = fin.encode();
            e.data = data; e.meta.own = data; e.orig = new byte[0]; e.prev = new byte[0]; e.bestF = 0; e.bestR = 0;
            saved(p, e, "extended at its " + (atEnd ? "end" : "start") + " by " + fmt(piece.length));
            answer.accept(said(c, "extend saved: " + fmt(piece.length) + " blocks at the " + (atEnd ? "end" : "start") + "; " + meta(p, e.id)));
        });
    }

    public static String rename(ServerPlayer p, String name, String newName) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        if (newName.isEmpty() || newName.length() > Routes.MAX_NAME || nameTaken(p, owner(p, e), newName, e)) return "bad name";
        e.name = newName;
        saved(p, e, "renamed");
        return "renamed: " + meta(p, e.id);
    }

    public static String colour(ServerPlayer p, String name, int c) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        e.meta.colour = c;
        saved(p, e, "colour " + c);
        return "colour set: " + meta(p, name);
    }

    /** Hide for this viewer only (route-editing: hide is per viewer), or show again. */
    public static String hide(ServerPlayer p, String name, boolean hide) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        if (hide) e.meta.hiddenBy.add(p.getUUID()); else e.meta.hiddenBy.remove(p.getUUID());
        saved(p, e, hide ? "hidden" : "shown");
        return (hide ? "hidden" : "shown") + " for you, hidden by " + e.meta.hiddenBy.size() + "; " + meta(p, name);
    }

    /** A stretch's rules (corridor, gait, lock or learn) set on a0..a1 of the line in hand; the line itself is unchanged. */
    public static String rule(ServerPlayer p, String name, double a0, double a1, String corridor, String gait, boolean lock) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) return "no such route";
        if (!RouteEditApi.canEdit(p, e)) return "not yours to edit";
        double b0 = Mth.clamp(Math.min(a0, a1), 0, line.length), b1 = Mth.clamp(Math.max(a0, a1), b0, line.length);
        String c = Net.WIDE.equals(corridor) ? Net.WIDE : Net.TRAIL, g = Edit.WALK.equals(gait) || Edit.FULL.equals(gait) ? gait : Edit.NORMAL;
        apply(p, e, line, b0, b1, line, b0, b1, h -> { h.corridor = c; h.gait = g; h.learn = !lock; return h; }, "edit: rules " + c + " " + g + (lock ? " lock" : " learn"));
        return "rules set: " + meta(p, name);
    }

    public static String stopAdd(ServerPlayer p, String name, double arc, double seconds) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) return "no such route";
        if (!RouteEditApi.canEdit(p, e)) return "not yours to edit";
        e.meta.push("before: stop added", e.data, System.currentTimeMillis());
        Edit.Stop st = new Edit.Stop();
        st.at = line.at(Mth.clamp(arc, 0, line.length)); st.waitTicks = (int) Math.round(Math.max(0, seconds) * 20);
        e.meta.stops.add(st);
        saved(p, e, "stop added at " + fmt(arc) + ", " + st.waitTicks + " ticks");
        return "stop added at " + fmt(arc) + ", " + st.waitTicks + " ticks; " + meta(p, name);
    }

    public static String stopRemove(ServerPlayer p, String name) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        int n = e.meta.stops.size();
        if (n > 0) { e.meta.push("before: stops removed", e.data, System.currentTimeMillis()); e.meta.stops.clear(); saved(p, e, "stops removed " + n); }
        return "stops removed " + n;
    }

    /** 1.4.10: remove one stop, by its place in the route's list. */
    public static String stopRemoveAt(ServerPlayer p, String name, int index) {
        Store.Saved e = find(p, name);
        if (e == null) return "no such route";
        if (index < 0 || index >= e.meta.stops.size()) return "no such stop";
        e.meta.push("before: stop removed", e.data, System.currentTimeMillis());
        e.meta.stops.remove(index);
        saved(p, e, "stop " + (index + 1) + " removed");
        return "stop removed; " + meta(p, e.id);
    }

    /** 1.4.10: move one stop to another point on the line (an arc), keeping its wait. */
    public static String stopMove(ServerPlayer p, String name, int index, double arc) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) return "no such route";
        if (index < 0 || index >= e.meta.stops.size()) return "no such stop";
        e.meta.push("before: stop moved", e.data, System.currentTimeMillis());
        e.meta.stops.get(index).at = line.at(Mth.clamp(arc, 0, line.length));
        saved(p, e, "stop " + (index + 1) + " moved to " + fmt(arc));
        return "stop moved; " + meta(p, e.id);
    }

    /** How far either side of the line a snap looks for the road it runs along. */
    public static final double SNAP_REACH = 8;

    /**
     * Snap a0..a1 to the road it runs along (Road: paths, TRMT, worn paths, RoadWeaver's roads, town streets): each block along the stretch
     * moves to the nearest road column within SNAP_REACH, smoothed over 3; refused when under half the stretch has a road near it. Then checked
     * and saved as a drawn line is.
     */
    public static void snap(ServerPlayer p, String name, double a0, double a1, boolean lock, Consumer<String> answer) {
        Store.Saved e = find(p, name);
        Route line = e == null ? null : Route.decode(e.data);
        if (line == null) { answer.accept("snap: no such route"); return; }
        ServerLevel l = (ServerLevel) p.level();
        double b0 = Mth.clamp(a0, 0, line.length), b1 = Mth.clamp(a1, b0, line.length);
        double x0 = 1e9, x1 = -1e9, z0 = 1e9, z1 = -1e9;
        for (double a = b0; a <= b1 + 1e-6; a += 1) { double[] q = line.at(a); x0 = Math.min(x0, q[0]); x1 = Math.max(x1, q[0]); z0 = Math.min(z0, q[2]); z1 = Math.max(z1, q[2]); }
        int R = (int) SNAP_REACH;
        Road road = new Road(l, Mth.floor(x0) - R, Mth.floor(z0) - R, Mth.floor(x1) + R, Mth.floor(z1) + R);
        List<double[]> raw = new ArrayList<>();
        int samples = 0, onRoad = 0; int[] kinds = new int[Road.NAMES.length]; double maxMove = 0;
        for (double a = b0 + 1; a <= b1 - 1 + 1e-6; a += 1) {
            double[] q = line.at(a); samples++;
            int bx = Mth.floor(q[0]), bz = Mth.floor(q[2]), kind = Road.NONE; double best = 1e9; double[] at = null;
            for (int dx = -R; dx <= R; dx++) for (int dz = -R; dz <= R; dz++) {
                double d = Math.hypot(bx + dx + 0.5 - q[0], bz + dz + 0.5 - q[2]);
                if (d > SNAP_REACH || d >= best) continue;
                int k = road.at(bx + dx, bz + dz);
                if (k != Road.NONE) { best = d; kind = k; at = new double[] {bx + dx + 0.5, bz + dz + 0.5}; }
            }
            if (at != null) {
                // eab-1b B5: the nearest road column is the road's near edge (a 2-wide path: its inner column), so the line ran along the edge and the
                // ride half off it. Centre it across the road: out both ways along the line's normal while it is still road (6 at most).
                double[] u = line.at(Math.min(line.length, a + 0.5)), v = line.at(Math.max(0, a - 0.5));
                double dx = u[0] - v[0], dz = u[2] - v[2], dl = Math.max(1e-6, Math.hypot(dx, dz)), nx = -dz / dl, nz = dx / dl, tp = 0, tm = 0;
                for (double t = 0.25; t <= 6; t += 0.25) { if (road.at(Mth.floor(at[0] + nx * t), Mth.floor(at[1] + nz * t)) == Road.NONE) break; tp = t; }
                for (double t = 0.25; t <= 6; t += 0.25) { if (road.at(Mth.floor(at[0] - nx * t), Mth.floor(at[1] - nz * t)) == Road.NONE) break; tm = t; }
                at = new double[] {at[0] + nx * (tp - tm) / 2, at[1] + nz * (tp - tm) / 2};
                onRoad++; kinds[kind]++; maxMove = Math.max(maxMove, Math.hypot(at[0] - q[0], at[1] - q[2])); raw.add(at);
            } else raw.add(new double[] {q[0], q[2]});
        }
        StringBuilder k = new StringBuilder();
        for (int i = 1; i < kinds.length; i++) if (kinds[i] > 0) k.append(k.length() == 0 ? "" : ", ").append(Road.NAMES[i]).append(" ").append(kinds[i]);
        String stats = onRoad + " of " + samples + " blocks on a road (" + (k.length() == 0 ? "none" : k) + "), moved up to " + fmt(maxMove) + "; RoadWeaver roads near " + road.rwRoads + " (" + road.rwSegments + " segments), towns near " + road.townsSeen;
        if (samples == 0 || onRoad * 2 < samples) { answer.accept("snap refused: no road along this stretch: " + stats); return; }
        List<double[]> pts = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            double sx = 0, sz = 0; int n = 0;
            for (int j = Math.max(0, i - 1); j <= Math.min(raw.size() - 1, i + 1); j++) { sx += raw.get(j)[0]; sz += raw.get(j)[1]; n++; }
            pts.add(new double[] {sx / n, sz / n});
        }
        // eab-1a B5: a snapped stretch rides the road it was snapped to: a Trail corridor (it holds the line), not one width that cuts the bends.
        setLine(p, name, b0, b1, pts, lock, Net.TRAIL, "edit: snap to road", "snap", true, c -> answer.accept(c.text() + " | " + stats));
    }

    public static boolean testOldStretchLearn;

    /** Does any stretch of this route learn? (1.3: the route's mode alone.) */
    static boolean learnsAnywhere(Store.Saved e) {
        if (testOldStretchLearn || e.meta.stretches.isEmpty()) return Net.WIDE.equals(e.mode);
        for (Edit.Stretch s : e.meta.stretches) if (s.learn) return true;
        return false;
    }

    /**
     * Kit B, lock or learn on rides: a learned line is kept only in the learning stretches; a locked stretch keeps the line it had. Each
     * stretch's ends are found on the learned line by projection, in order; the pieces are stitched.
     */
    static Route mergeLearned(Store.Saved e, Route old, Route learned) {
        if (testOldStretchLearn || old == null || e.meta.stretches.isEmpty()) return learned;
        boolean all = true; for (Edit.Stretch s : e.meta.stretches) all &= s.learn;
        if (all) return learned;
        double[][] ar = Edit.arcs(e.meta, old);
        List<Route> pieces = new ArrayList<>();
        double n0 = 0;
        for (int i = 0; i < ar.length; i++) {
            Edit.Stretch s = e.meta.stretches.get(i);
            double n1 = i == ar.length - 1 ? learned.length : Math.max(n0, proj(learned, s.to, n0));
            pieces.add(s.learn ? learned.slice(n0, n1) : old.slice(ar[i][0], ar[i][1]));
            n0 = n1;
        }
        return Route.stitch(pieces);
    }

    private static double proj(Route r, double[] pos, double from) { double[] o = new double[2]; r.project(pos[0], pos[1], pos[2], from, r.length, o); return o[0]; }

    private static double projected(double[] pos, Route r) { double[] o = new double[2]; r.project(pos[0], pos[1], pos[2], 0, r.length, o); return o[0]; }
}
