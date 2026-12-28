package com.forgeward.routes;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Server side, on the server thread; the checks and saves answer on the server thread through a callback, because the planner's
 * walk runs off it. - Check without saving: a drawn line, an extension or a re-plan, answered with where it fails, why, and the
 * nearest rideable line as points. The screen shows red and keeps Save off until it is fixed. Answers that go to a player or a
 * log carry no positions; Check's points are for the screen only.
 */
public final class RouteEditApi {
    private RouteEditApi() {}

    /**
     * One check's answer.
     * reason: "ok", "unrideable", "unseen", "no_route", "not_allowed" or "too_long". why: one line for the screen. text: the whole one-line
     * answer (what the test commands print). failIn: blocks from the piece's start to where red begins (-1 when ok); failAt: that point
     * {x, y, z} (null when ok). line: the piece exactly as it would be saved, {x, y, z} points. suggestion: the nearest rideable line over seen
     * land, {x, y, z} points, empty when there is none.
     */
    public record Check(boolean ok, String reason, String why, String text, double failIn, double[] failAt, List<double[]> line, List<double[]> suggestion) {
        static Check fail(String reason, String text) { return new Check(false, reason, text, text, -1, null, List.of(), List.of()); }
    }

    // ---- hooks ----

    public interface SeenLand { boolean seen(ServerLevel level, int chunkX, int chunkZ, UUID company, UUID player); }
    /** Does this owner trust this player with their routes? */
    public interface Trusted { boolean trusted(UUID owner, UUID player); }
    /** Default: forgeward_company's CompanyApi.choices, read by reflection. */
    public interface Partners { boolean partner(ServerPlayer player, UUID company); }

    private static final SeenLand ALL_SEEN = (l, x, z, c, p) -> true;
    private static volatile SeenLand seen = ALL_SEEN;
    private static volatile Trusted trusted = (o, p) -> false;
    private static volatile Partners partners = RouteEditApi::companyApiPartner;
    private static volatile String seenBy = "default (all land seen)", trustedBy = "default (nobody)", partnersBy = "forgeward_company CompanyApi";

    /** The map calls this once, at its setup. null puts the default back. */
    public static void setSeenLand(SeenLand s) { seen = s == null ? ALL_SEEN : s; seenBy = s == null ? "default (all land seen)" : s.getClass().getName(); }
    public static void setTrusted(Trusted t) { trusted = t == null ? (o, p) -> false : t; trustedBy = t == null ? "default (nobody)" : t.getClass().getName(); }
    public static void setPartners(Partners p) { partners = p == null ? RouteEditApi::companyApiPartner : p; partnersBy = p == null ? "forgeward_company CompanyApi" : p.getClass().getName(); }

    /** For the start-up line: which hooks are filled. */
    public static String hooks() {
        return "seen land " + (seen == ALL_SEEN ? "default (all land seen)" : seenBy) + ", trusted " + trustedBy + ", partners " + partnersBy
                + (partnersBy.startsWith("forgeward_company") ? (companyApi() != null ? " (found)" : " (absent: company routes edit by owner only)") : "");
    }

    public static boolean testOldSeen;
    static boolean oldSeen() { return testOldSeen && Routes.TESTENV; }

    // ---- who edits ----

    private static java.lang.reflect.Method choices;
    private static boolean looked;

    private static java.lang.reflect.Method companyApi() {
        if (!looked) {
            looked = true;
            try {
                if (net.neoforged.fml.ModList.get().isLoaded("forgeward_company"))
                    choices = Class.forName("com.forgeward.company.CompanyApi").getMethod("choices", ServerPlayer.class);
            } catch (Throwable t) { Routes.LOG.warn("[forgeward_routes] company partners: CompanyApi.choices not found ({}); company routes edit by owner only", t.toString()); }
        }
        return choices;
    }

    private static boolean companyApiPartner(ServerPlayer p, UUID company) {
        java.lang.reflect.Method m = companyApi();
        if (m == null || company == null) return false;
        try {
            for (Object o : (List<?>) m.invoke(null, p)) if (o instanceof String[] a && a.length > 0 && company.toString().equals(a[0])) return true;
        } catch (Throwable t) { Routes.LOG.warn("[forgeward_routes] company partners: CompanyApi.choices failed: {}", t.toString()); }
        return false;
    }

    public static boolean isPartner(ServerPlayer p, UUID company) { return company != null && partners.partner(p, company); }

    public static boolean canEdit(ServerPlayer p, Store.Saved r) {
        UUID owner = Store.get(p.server).ownerOf(r);
        if (owner == null) return false;
        if (owner.equals(p.getUUID())) return true;
        if (trusted.trusted(owner, p.getUUID())) return true;
        return isPartner(p, r.meta.company);
    }

    /** The routes this player may edit in this dimension: their own, then others' they may edit. */
    public static List<Store.Saved> editable(ServerPlayer p, String dim) {
        Store s = Store.get(p.server);
        List<Store.Saved> out = new ArrayList<>();
        for (Store.Saved e : s.of(p.getUUID())) if (dim == null || dim.equals(e.dim)) out.add(e);
        for (var en : s.routes.entrySet()) {
            if (en.getKey().equals(p.getUUID())) continue;
            for (Store.Saved e : en.getValue()) if ((dim == null || dim.equals(e.dim)) && canEdit(p, e)) out.add(e);
        }
        return out;
    }

    /** A point (a click on the map) projected onto the route's full line: its arc. -1 if the line won't decode. */
    public static double arcAt(Store.Saved r, double x, double z) {
        Route line = Route.decode(r.data);
        if (line == null) return -1;
        double[] o = new double[2];
        double y = line.at(0)[1];
        line.project(x, y, z, 0, line.length, o);
        return o[0];
    }

    /** The route stays in the owner's list (nothing rewritten); its route-scoped no-go areas move with it to the new key. */
    public static String assignCompany(ServerPlayer p, String routeId, UUID company) {
        Store s = Store.get(p.server);
        Store.Saved e = EditOps.find(p, routeId);
        if (e == null) return "company: no such route";
        UUID owner = s.ownerOf(e);
        if (!p.getUUID().equals(owner)) return "company: only the route's owner can move it";
        if (company != null && !isPartner(p, company)) return "company: not a partner of that company";
        if (java.util.Objects.equals(company, e.meta.company)) return "company: unchanged, " + (company == null ? "personal" : "already the company's");
        String from = Store.areaKey(owner, e);
        e.meta.company = company;
        String to = Store.areaKey(owner, e);
        List<Edit.Area> moved = new ArrayList<>();
        s.areasOf(from).removeIf(a -> { if (e.id.equals(a.scope)) { moved.add(a); return true; } return false; });
        s.areasOf(to).addAll(moved);
        s.setDirty();
        EditOps.notifyOwner(p, e);
        changed(e);
        Routes.sendAreas(p, s);
        Routes.LOG.info("[forgeward_routes] edit for {} on \"{}\": {}, {} no-go areas moved with it", p.getGameProfile().getName(), e.name, company == null ? "made personal" : "given to a company", moved.size());
        return "company set: " + (company == null ? "personal" : "company") + ", " + moved.size() + " areas moved; " + EditOps.meta(p, e.id);
    }

    // ---- check without saving, and the saves ----

    public static void checkSetLine(ServerPlayer p, String routeId, double a0, double a1, List<double[]> xz, Consumer<Check> answer) {
        EditOps.setLine(p, routeId, a0, a1, xz, false, Net.TRAIL, "edit: drawn line", "setline", false, answer);
    }
    public static void setLine(ServerPlayer p, String routeId, double a0, double a1, List<double[]> xz, boolean lock, Consumer<Check> answer) {
        EditOps.setLine(p, routeId, a0, a1, xz, lock, Net.TRAIL, "edit: drawn line", "setline", true, answer);
    }
    public static void checkExtend(ServerPlayer p, String routeId, boolean atEnd, List<double[]> xz, Consumer<Check> answer) {
        EditOps.extend(p, routeId, atEnd, xz, false, false, answer);
    }
    public static void extend(ServerPlayer p, String routeId, boolean atEnd, List<double[]> xz, boolean lock, Consumer<Check> answer) {
        EditOps.extend(p, routeId, atEnd, xz, lock, true, answer);
    }
    public static void checkReplan(ServerPlayer p, String routeId, double a0, double a1, Consumer<Check> answer) {
        EditOps.replan(p, routeId, a0, a1, false, false, answer);
    }
    public static void replan(ServerPlayer p, String routeId, double a0, double a1, boolean lock, Consumer<Check> answer) {
        EditOps.replan(p, routeId, a0, a1, lock, true, answer);
    }

    /** A stretch's rules: corridor "trail"|"wide", gait "walk"|"normal"|"full", lock or learn. a0 > a1 is taken the other way round. */
    public static String rule(ServerPlayer p, String routeId, double a0, double a1, String corridor, String gait, boolean lock) { return EditOps.rule(p, routeId, a0, a1, corridor, gait, lock); }
    /** Back to the n-th newest kept version (n as in history(): 1 = the newest). */
    public static String rollback(ServerPlayer p, String routeId, int n) { return EditOps.rollback(p, routeId, n); }
    public static String rename(ServerPlayer p, String routeId, String name) { return EditOps.rename(p, routeId, name); }
    public static String colour(ServerPlayer p, String routeId, int colour) { return EditOps.colour(p, routeId, colour); }
    /** Hidden for this viewer only. */
    public static String hide(ServerPlayer p, String routeId, boolean hide) { return EditOps.hide(p, routeId, hide); }

    /** Snap a0..a1 to the road it runs along, then check and save it as a drawn line is (refused when under half of it has a road near). */
    public static void snap(ServerPlayer p, String routeId, double a0, double a1, boolean lock, Consumer<String> answer) { EditOps.snap(p, routeId, Math.min(a0, a1), Math.max(a0, a1), lock, answer); }
    public static String split(ServerPlayer p, String routeId, double arc, String newName) { return EditOps.split(p, routeId, arc, newName); }
    /** Join route b onto route a's end (nearer end first); a re-planned connector when the ends are more than 8 blocks apart. b goes. */
    public static void join(ServerPlayer p, String routeIdA, String routeIdB, Consumer<String> answer) { EditOps.join(p, routeIdA, routeIdB, answer); }
    /** A stop at an arc, waiting this many seconds. */
    public static String stopAdd(ServerPlayer p, String routeId, double arc, double seconds) { return EditOps.stopAdd(p, routeId, arc, seconds); }
    /** Remove one stop (its place in the route's stops list). */
    public static String stopRemove(ServerPlayer p, String routeId, int index) { return EditOps.stopRemoveAt(p, routeId, index); }
    /** Move one stop to another arc on the line, keeping its wait. */
    public static String stopMove(ServerPlayer p, String routeId, int index, double arc) { return EditOps.stopMove(p, routeId, index, arc); }

    public static List<Store.Saved> ofCompany(net.minecraft.server.MinecraftServer server, UUID company) {
        List<Store.Saved> out = new ArrayList<>();
        if (company == null) return out;
        for (List<Store.Saved> l : Store.get(server).routes.values()) for (Store.Saved e : l) if (company.equals(e.meta.company)) out.add(e);
        return out;
    }

    /** One kept version: n (1 = the newest, as rollback takes it), what made it, when (epoch ms), its line's length and stretches. */
    public record Version(int n, String note, long time, double length, int stretches) {}

    /** The route's kept versions, newest first; empty if the player may not edit it. */
    public static List<Version> history(ServerPlayer p, String routeId) {
        Store.Saved e = EditOps.find(p, routeId);
        List<Version> out = new ArrayList<>();
        if (e == null) return out;
        for (int i = e.meta.history.size() - 1, n = 1; i >= 0; i--, n++) {
            Edit.Version v = e.meta.history.get(i);
            Route r = Route.decode(v.data);
            out.add(new Version(n, v.note, v.time, r == null ? 0 : r.length, v.stretches.size()));
        }
        return out;
    }

    /**
     * Paint a no-go area: a rectangle (a, b, c, d = x0, z0, x1, z1) or a circle (a, b, c = centre x, z and radius). With a
     * route: scope "route" keeps it to that route, "all" to every route under that route's key. With no route: the player's own,
     * scope "all".
     */
    public static String nogoAdd(ServerPlayer p, String routeIdOrNull, boolean circle, double a, double b, double c, double d, String scope) {
        if (routeIdOrNull == null) return EditOps.nogoAdd(p, null, circle, a, b, c, d, "all");
        Store.Saved e = EditOps.find(p, routeIdOrNull);
        if (e == null) return "no such route";
        if ("route".equals(scope)) return EditOps.nogoAdd(p, null, circle, a, b, c, d, e.id);
        if (e.meta.company != null) return EditOps.nogoAdd(p, e.meta.company, circle, a, b, c, d, "all");
        UUID owner = Store.get(p.server).ownerOf(e);
        if (!p.getUUID().equals(owner)) return "only the owner paints over all of a personal route's owner's routes";
        return EditOps.nogoAdd(p, null, circle, a, b, c, d, "all");
    }

    static List<String> keysOf(ServerPlayer p) {
        List<String> ks = new ArrayList<>(List.of(p.getUUID().toString()));
        for (String k : Store.get(p.server).areas.keySet()) {
            if (ks.contains(k)) continue;
            try { if (isPartner(p, UUID.fromString(k))) ks.add(k); } catch (IllegalArgumentException x) { /* not a UUID key */ }
        }
        return ks;
    }

    public static String nogoRemove(ServerPlayer p, String areaId) {
        Store s = Store.get(p.server);
        for (String k : keysOf(p)) if (s.areasOf(k).removeIf(x -> x.id.equals(areaId))) { s.setDirty(); Routes.sendAreas(p, s); return "nogo removed 1"; }
        return "nogo removed 0";
    }

    public static List<Edit.Area> nogoList(ServerPlayer p, String dim) {
        Store s = Store.get(p.server);
        List<Edit.Area> out = new ArrayList<>();
        for (String k : keysOf(p)) for (Edit.Area a : s.areasOf(k)) if (dim == null || dim.equals(a.dim)) { Edit.Area c = Edit.Area.load(a.sendTag(k)); out.add(c); }
        return out;
    }

    // ---- change listener ----

    private static final List<Consumer<Store.Saved>> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public static void onChanged(Consumer<Store.Saved> l) { if (l != null) listeners.add(l); }

    static void changed(Store.Saved e) {
        for (Consumer<Store.Saved> l : listeners) {
            try { l.accept(e); } catch (Throwable t) { Routes.LOG.warn("[forgeward_routes] a route-change listener failed: {}", t.toString()); }
        }
    }

    // ---- seen land ----

    /** Whose sight a route's edits are judged by. */
    record Who(UUID company, UUID player) {}

    static Who who(ServerPlayer p, Store.Saved e) { return new Who(e == null ? null : e.meta.company, p.getUUID()); }

    /** The first arc in c0..c1 of the line whose chunk isn't seen, or -1. Sampled each block; each chunk asked once. */
    static double firstUnseen(ServerLevel l, Who who, Route r, double c0, double c1) {
        if (seen == ALL_SEEN || oldSeen()) return -1;
        Set<Long> asked = new HashSet<>();
        for (double a = c0; a <= c1 + 1e-6; a += 1) {
            double[] q = r.at(Math.min(a, c1));
            int cx = net.minecraft.util.Mth.floor(q[0]) >> 4, cz = net.minecraft.util.Mth.floor(q[2]) >> 4;
            if (!asked.add(ChunkPos.asLong(cx, cz))) continue;
            if (!seen.seen(l, cx, cz, who.company(), who.player())) return Math.min(a, c1);
        }
        return -1;
    }

    /** Every unseen chunk in a block box, for a walk to keep out of (empty with the default hook). */
    static Set<Long> unseenIn(ServerLevel l, Who who, int x0, int z0, int x1, int z1) {
        if (who == null || seen == ALL_SEEN || oldSeen()) return Set.of();
        Set<Long> out = new HashSet<>();
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++)
            if (!seen.seen(l, cx, cz, who.company(), who.player())) out.add(ChunkPos.asLong(cx, cz));
        return out;
    }

    static String selfCheck() {
        UUID c = new UUID(0x1231L, 0x143L);
        Edit.Meta m = new Edit.Meta();
        m.company = c;
        if (!c.equals(Edit.Meta.load(m.save()).company)) return "company lost on save and load";
        m.company = null;
        net.minecraft.nbt.CompoundTag t = m.save();
        if (t.contains("company") || Edit.Meta.load(t).company != null) return "a personal route wrote a company";
        Edit.Area a = new Edit.Area(); a.id = "t"; a.dim = "d"; a.x0 = 0; a.z0 = 0; a.x1 = 3; a.z1 = 3;
        if (a.save().contains("key")) return "an area stores its key";
        if (!"k".equals(Edit.Area.load(a.sendTag("k")).key)) return "an area's key not sent";
        Edit.Areas u = new Edit.Areas(List.of(a)).withUnseen(Set.of(ChunkPos.asLong(2, 0)));
        if (!u.holds(1, 1) || !u.holds(40, 5) || u.holds(20, 5) || u.isEmpty()) return "unseen chunks don't hold as no-go";
        if (!Edit.Areas.NONE.withUnseen(Set.of()).isEmpty()) return "no unseen land made areas";
        return null;
    }

    static List<double[]> points(Route r) {
        List<double[]> out = new ArrayList<>(r.size());
        for (int i = 0; i < r.size(); i++) out.add(new double[] {r.x[i], r.y[i], r.z[i]});
        return out;
    }
}
