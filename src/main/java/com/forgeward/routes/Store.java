package com.forgeward.routes;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Each player's routes, with the world. It only goes dirty when someone saves, renames or deletes. */
public final class Store extends SavedData {
    public static final int MAX_PER_PLAYER = 64;

    public static final class Saved {
        public String id, name, by, dim;
        public byte[] data;
        /** Version 2: the recording when data is a learned line (empty = the same), the corridor mode, the recording's ticks, the best ride each way. */
        public byte[] orig = new byte[0];
        public String mode = Net.TRAIL;
        public int recTicks, bestF, bestR;
        /** Never sent to clients. */
        public byte[] prev = new byte[0];
        /** A v2 route is upgraded on load. */
        public Edit.Meta meta = new Edit.Meta();

        public Net.Entry entry(boolean first) { return new Net.Entry(first, id, name, by, dim, data, orig, mode, recTicks, bestF, bestR); }
        public byte[] recording() { return orig.length > 0 ? orig : data; }
    }

    final Map<UUID, List<Saved>> routes = new HashMap<>();
    final Map<UUID, CompoundTag> homes = new HashMap<>();   // {x, y, z, dim}
    final Map<String, List<Edit.Area>> areas = new HashMap<>();
    /** How many v2 routes the last load upgraded to v3 (one stretch with the old mode). */
    public int upgraded;

    public List<Edit.Area> areasOf(String owner) { return areas.computeIfAbsent(owner, k -> new ArrayList<>()); }

    /** The areas that apply to one route of this owner in this dimension: scope all, or that route. */
    public Edit.Areas areasFor(String owner, String dim, String routeId) {
        List<Edit.Area> out = new ArrayList<>();
        for (Edit.Area a : areas.getOrDefault(owner, List.of())) if (a.dim.equals(dim) && (routeId == null ? "all".equals(a.scope) : a.appliesTo(routeId))) out.add(a);
        return out.isEmpty() ? Edit.Areas.NONE : new Edit.Areas(out);
    }

    public static Store get(MinecraftServer s) {
        return s.getLevel(Level.OVERWORLD).getDataStorage().computeIfAbsent(new SavedData.Factory<>(Store::new, Store::load), "forgeward_routes");
    }

    public List<Saved> of(UUID p) { return routes.computeIfAbsent(p, k -> new ArrayList<>()); }

    /** 1.4.3: whose list a route is kept in, or null if it has gone. */
    public UUID ownerOf(Saved e) {
        for (Map.Entry<UUID, List<Saved>> en : routes.entrySet()) for (Saved x : en.getValue()) if (x == e) return en.getKey();
        return null;
    }

    /** 1.4.3: any route by its id, whoever keeps it. */
    public Saved byId(String id) {
        for (List<Saved> l : routes.values()) for (Saved x : l) if (x.id.equals(id)) return x;
        return null;
    }

    public static String areaKey(UUID owner, Saved e) { return e.meta.company != null ? e.meta.company.toString() : String.valueOf(owner); }

    /** 1.4.9, for the self-report: saved routes by arrival option, e.g. "post 12, off_stay 2". */
    public String arrivalCounts() {
        Map<String, Integer> n = new java.util.LinkedHashMap<>();
        for (String a : Net.ARRIVALS) n.put(a, 0);
        for (List<Saved> l : routes.values()) for (Saved x : l) n.merge(x.meta.arrival(), 1, Integer::sum);
        StringBuilder b = new StringBuilder();
        n.forEach((k, v) -> { if (b.length() > 0) b.append(", "); b.append(k).append(' ').append(v); });
        return b.toString();
    }

    public int total() { int n = 0; for (List<Saved> l : routes.values()) n += l.size(); return n; }

    private static Store load(CompoundTag t, HolderLookup.Provider r) {
        Store s = new Store();
        CompoundTag h = t.getCompound("homes");
        CompoundTag ng = t.getCompound("nogo");
        for (String key : ng.getAllKeys()) { ListTag al = ng.getList(key, Tag.TAG_COMPOUND); List<Edit.Area> as = s.areasOf(key); for (int i = 0; i < al.size(); i++) as.add(Edit.Area.load(al.getCompound(i))); }
        for (String key : h.getAllKeys()) s.homes.put(UUID.fromString(key), h.getCompound(key));
        for (String key : t.getAllKeys()) {
            UUID u;
            try { u = UUID.fromString(key); } catch (IllegalArgumentException x) { continue; }
            ListTag l = t.getList(key, Tag.TAG_COMPOUND);
            for (int i = 0; i < l.size(); i++) {
                CompoundTag c = l.getCompound(i);
                Saved e = new Saved();
                e.id = c.getString("id"); e.name = c.getString("name"); e.by = c.getString("by"); e.dim = c.getString("dim");
                e.data = c.getByteArray("data");
                e.orig = c.getByteArray("orig");
                e.mode = Net.WIDE.equals(c.getString("mode")) ? Net.WIDE : Net.TRAIL;
                e.recTicks = c.getInt("rec_ticks"); e.bestF = c.getInt("best_f"); e.bestR = c.getInt("best_r");
                e.prev = c.getByteArray("prev");
                if (c.contains("meta")) e.meta = Edit.Meta.load(c.getCompound("meta"));
                else { Route line = Route.decode(e.data); if (line != null && line.size() > 1) { e.meta = Edit.Meta.upgrade(line, e.mode); s.upgraded++; } }
                s.of(u).add(e);
            }
        }
        s.repairEnds();
        return s;
    }

    /** What the last load found: learned Wide routes, those whose ends had crept, those put back to their recording. For the self-report. */
    public int learnedSeen, endsMoved, putBack;
    public double worstEndOff;

    /**
     * 1.1.2 learned lines kept wherever a ride happened to stop, so a route's ends crept inward. A learned line more than 1
     * block off its recording's ends goes back to the recording, and its best rides go too: they were timed on a shorter line,
     * so no ride of the whole route could ever beat them and it would never learn again. Within 1 block, the ends are just put
     * back exactly.
     */
    void repairEnds() {
        for (List<Saved> list : routes.values()) for (Saved e : list) {
            if (e.orig.length == 0) continue;
            Route rec = Route.decode(e.orig), line = Route.decode(e.data);
            if (rec == null || line == null) continue;
            learnedSeen++;
            double off = line.endsOff(rec);
            worstEndOff = Math.max(worstEndOff, off);
            if (off < 1e-3) continue;
            endsMoved++;
            byte[] pinned = off > 1 ? null : line.withEnds(rec).encode();
            if (pinned == null || pinned.length > Route.MAX_BYTES || Route.decode(pinned) == null) {
                e.data = e.orig; e.orig = new byte[0]; e.prev = new byte[0]; e.bestF = 0; e.bestR = 0; putBack++;   // 1.2.0: the detour undo would bring the crept line back
            } else e.data = pinned;
        }
        if (endsMoved > 0) setDirty();
        Routes.LOG.info("[forgeward_routes] route ends check: {} learned Wide routes, {} with ends moved (worst {} blocks), {} put back to their recording, {} re-pinned",
                learnedSeen, endsMoved, String.format("%.1f", worstEndOff), putBack, endsMoved - putBack);
    }

    @Override public CompoundTag save(CompoundTag t, HolderLookup.Provider r) {
        routes.forEach((u, list) -> {
            ListTag l = new ListTag();
            for (Saved e : list) {
                CompoundTag c = new CompoundTag();
                c.putString("id", e.id); c.putString("name", e.name); c.putString("by", e.by); c.putString("dim", e.dim);
                c.putByteArray("data", e.data);
                if (e.orig.length > 0) c.putByteArray("orig", e.orig);
                c.putString("mode", e.mode);
                c.putInt("rec_ticks", e.recTicks); c.putInt("best_f", e.bestF); c.putInt("best_r", e.bestR);
                if (e.prev.length > 0) c.putByteArray("prev", e.prev);
                c.put("meta", e.meta.save());
                l.add(c);
            }
            t.put(u.toString(), l);
        });
        CompoundTag h = new CompoundTag();
        homes.forEach((u, c) -> h.put(u.toString(), c));
        t.put("homes", h);
        CompoundTag ng = new CompoundTag();
        areas.forEach((k, list) -> { ListTag al = new ListTag(); for (Edit.Area a : list) al.add(a.save()); ng.put(k, al); });
        t.put("nogo", ng);
        return t;
    }
}
