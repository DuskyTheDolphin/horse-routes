package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** This client's copy of the player's routes, as the server last told it. Asked for once on joining. */
public final class ClientRoutes {
    private ClientRoutes() {}

    public static final class Item {
        public String id, name, by, dim;
        public byte[] data, orig;
        public Route route;
        public String mode = Net.TRAIL;
        public int recTicks, bestF, bestR;
        public boolean wide() { return Net.WIDE.equals(mode); }
        /** A Wide route that has learned a line of its own: the recording is still there to go back to. */
        public boolean learned() { return orig != null && orig.length > 0 && !Arrays.equals(orig, data); }
    }

    private static final List<Item> items = new ArrayList<>();
    private static Net.HomeAt home;
    private static List<HomePlan.Source> planSources;
    private static List<double[]> planJoins;
    private static String planDim;

    public static Net.HomeAt home() { return home; }
    static void home(Net.HomeAt m) { home = m.set() ? m : null; }

    /** The routes in this dimension, and how they join: worked out when first wanted after a route changes (about 20 ms at the limit of 64). */
    static List<HomePlan.Source> sources(String dim) {
        if (planSources != null && dim.equals(planDim)) return planSources;
        List<HomePlan.Source> s = new ArrayList<>();
        for (Item i : items) if (dim.equals(i.dim)) s.add(new HomePlan.Source(i.name, i.route));
        long t = System.nanoTime();
        planJoins = HomePlan.joins(s);
        planSources = s;
        planDim = dim;
        Routes.LOG.info("[forgeward_routes] home: {} routes, {} joins, worked out in {} ms", s.size(), planJoins.size(), (System.nanoTime() - t) / 1_000_000);
        return s;
    }
    static List<double[]> joins() { return planJoins; }

    public static List<Item> all() { return items; }

    static void clear() { items.clear(); home = null; planSources = null; metas.clear(); undos.clear(); areas = List.of(); }

    private static final java.util.Map<String, Edit.Meta> metas = new java.util.HashMap<>();
    private static List<Edit.Area> areas = List.of();

    static void meta(Net.RouteMeta m) {
        metas.put(m.id(), Edit.Meta.load(m.meta()));
        undos.put(m.id(), m.meta().getInt("undos"));
        if (Minecraft.getInstance().screen instanceof RouteDetailScreen d) d.refresh();   // 1.4.9: the arrival button shows the new option
    }
    public static Edit.Meta metaOf(String id) { return metas.get(id); }

    /** 1.4.11: how many kept changes this route can step back through (the route screen's undo). */
    private static final java.util.Map<String, Integer> undos = new java.util.HashMap<>();
    public static int undosOf(String id) { return undos.getOrDefault(id, 0); }

    static void areas(Net.NoGo m) {
        List<Edit.Area> l = new ArrayList<>();
        net.minecraft.nbt.ListTag t = m.areas().getList("areas", net.minecraft.nbt.Tag.TAG_COMPOUND);
        for (int i = 0; i < t.size(); i++) l.add(Edit.Area.load(t.getCompound(i)));
        areas = l;
        Routes.LOG.info("[forgeward_routes] no-go areas from the server: {}", l.size());
    }

    /** The areas a ride of this route keeps out of: in its dimension, scope all or this route. */
    public static Edit.Areas areasFor(String routeId, String dim) {
        List<Edit.Area> out = new ArrayList<>();
        Edit.Meta m = routeId == null ? null : metas.get(routeId);
        var me = net.minecraft.client.Minecraft.getInstance().player;
        String key = m != null && m.company != null ? m.company.toString() : me == null ? "" : me.getUUID().toString();
        for (Edit.Area a : areas) if (a.dim.equals(dim) && a.appliesTo(routeId == null ? "" : routeId) && (a.key.isEmpty() || a.key.equals(key))) out.add(a);
        return out.isEmpty() ? Edit.Areas.NONE : new Edit.Areas(out);
    }

    public static Item byId(String id) {
        for (Item i : items) if (i.id.equals(id)) return i;
        return null;
    }

    static void entry(Net.Entry m) {
        planSources = null;
        if (m.first()) items.clear();
        if (m.id().isEmpty()) return;
        Route r = Route.decode(m.data());
        if (r == null) return;
        Item i = byId(m.id());
        if (i == null) { i = new Item(); i.id = m.id(); items.add(i); }
        i.name = m.name(); i.by = m.by(); i.dim = m.dim(); i.data = m.data(); i.route = r;
        i.orig = m.orig(); i.mode = m.mode(); i.recTicks = m.recTicks(); i.bestF = m.bestF(); i.bestR = m.bestR();
        if (Minecraft.getInstance().screen instanceof RouteScreen s) s.refresh();
        if (Minecraft.getInstance().screen instanceof RouteDetailScreen d) d.refresh();
    }

    static void gone(String id) {
        planSources = null;
        Item i = byId(id);
        if (i != null) items.remove(i);
        RouteKeys.forget(id);
        if (Minecraft.getInstance().screen instanceof RouteScreen s) s.refresh();
    }

    /** Route clipboards in my pack's pockets that I haven't got yet, as the server read them: {"pack:<key>", name, by}. */
    static List<Object[]> packRows = new ArrayList<>();

    static void packClips(Net.PackClips m) {
        List<Object[]> l = new ArrayList<>();
        for (net.minecraft.nbt.Tag x : m.rows().getList("rows", net.minecraft.nbt.Tag.TAG_COMPOUND)) {
            CompoundTag r = (CompoundTag) x;
            l.add(new Object[] {r.getString("key"), r.getString("name"), r.getString("by")});
        }
        packRows = l;
        if (Minecraft.getInstance().screen instanceof RouteScreen s) s.refresh();
    }

    public static List<Object[]> onClipboards(LocalPlayer p) {
        List<Object[]> out = new ArrayList<>();
        List<byte[]> seen = new ArrayList<>();
        for (int s = 0; s < p.getInventory().getContainerSize(); s++) {
            ItemStack st = p.getInventory().getItem(s);
            CompoundTag t = Carrier.read(st);
            if (t == null) continue;
            byte[] d = t.getByteArray("data");
            boolean known = false;
            for (Item i : items) known |= Arrays.equals(i.data, d) || i.orig != null && Arrays.equals(i.orig, d);
            for (byte[] b : seen) known |= Arrays.equals(b, d);
            if (known || Route.decode(d) == null) continue;
            seen.add(d);
            out.add(new Object[] {Integer.toString(s), t.getString("name"), t.getString("by")});
        }
        out.addAll(packRows);
        return out;
    }

    public static boolean here(Item i, LocalPlayer p) { return p.level().dimension().location().toString().equals(i.dim); }

    /** Distance from whatever the player's on to the nearest point of the route, or infinity in another dimension. */
    public static double away(Item i, LocalPlayer p) {
        if (!here(i, p)) return Double.MAX_VALUE;
        Entity at = p.getRootVehicle();
        return Follower.nearest(i.route, at.getX(), at.getY(), at.getZ())[1];
    }
}
