package com.forgeward.routes;

import com.mojang.logging.LogUtils;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.equipment.clipboard.ClipboardContent;
import com.simibubi.create.content.equipment.clipboard.ClipboardEntry;
import com.simibubi.create.content.equipment.clipboard.ClipboardOverrides;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The rider's client records a line and later steers along it, because a ridden horse is moved by its rider's client
 * (ServerGamePacketListenerImpl.handleMoveVehicle takes the position it sends). The server's part is keeping each player's
 * routes with the world and writing one onto a clipboard to hand over: no chunk tickets, no path work, nothing on tick.
 */
@Mod(Routes.MOD_ID)
public final class Routes {
    public static final String MOD_ID = "forgeward_routes";
    public static final String VERSION = "1.5.0";
    public static final int MAX_NAME = 40;
    static final Logger LOG = LogUtils.getLogger();

    static final Map<UUID, Long> lastSave = new HashMap<>();
    private static int saved, refused;

    public Routes(IEventBus modBus, net.neoforged.fml.ModContainer container) {
        container.registerConfig(net.neoforged.fml.config.ModConfig.Type.SERVER, Wear.SPEC);
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.LevelTickEvent.Post.class, Wear::tick);
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.RegisterCommandsEvent.class, e -> Wear.commands(e.getDispatcher()));
        modBus.addListener(RegisterPayloadHandlersEvent.class, Routes::payloads);
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> LOG.info(
                "[forgeward_routes] {} server ready: {} routes and {} homes kept with the world, clipboards share ({}), payloads optional, chunk tickets 0, server path work 0, learned ends check {}, worn paths {} at {} rides, a learned stretch held from wear for {} rides, detour and whole-ride learning with one undo; route clipboards in pack pockets {}",
                VERSION, Store.get(e.getServer()).total(), Store.get(e.getServer()).homes.size(), Carrier.TAG, Route.endsCheck(), Wear.ENABLED.get() ? "on" : "off", Wear.RIDES.get(), Wear.HOLD_RIDES,
                net.neoforged.fml.ModList.get().isLoaded("forgeward_inventory") ? "read + written through the pack (share onto a packed blank, add by key, pack rows payload)" : "off (forgeward_inventory absent)"));
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> LOG.info("[forgeward_routes] {} hitching arrival: a ride that arrives (route, Home, ride-to-a-place) walks to the nearest free post within {} blocks of its end, trying up to {} in turn; posts: {}",
                VERSION, Math.round(HITCH_RANGE), Net.HitchSpots.MAX, hitchHook == null ? "none (forgeward_hitching absent: rides stop mounted)" : hitchHook.describe()));
        // 1.4.9: arrival options, set per saved route on the route screen; how many routes use each.
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> LOG.info("[forgeward_routes] {} arrival options: per saved route {}; Home and ride-to-a-place keep the post; routes set: {}; Stay on get off {}",
                VERSION, String.join("/", Net.ARRIVALS), Store.get(e.getServer()).arrivalCounts(), ArriveOff.stayWorks() ? "on (Icy's)" : "off (Icy's Better Horses absent: the horse is only let go)"));
        // 1.3.0 2E: does DH answer terrain questions on this server? One line about a minute after start (DhTerrain).
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> DhTerrain.probeLater(e.getServer()));
        // 1.3.0 2E: the rough planner's prep (1 ms a tick at most), its chunk-load count (must stay 0) and its "generated" self-check.
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.ServerTickEvent.Post.class, e -> RoughPlan.tick(e.getServer()));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.ServerTickEvent.Post.class, e -> ServerFooting.report(e.getServer()));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.level.ChunkEvent.Load.class, e -> { if (RoughPlan.inFlight > 0 && e.getLevel() instanceof net.minecraft.server.level.ServerLevel) RoughPlan.loadsWhilePlanning++; });
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> RoughPlan.selfCheck(e.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> {
            Store s = Store.get(e.getServer());
            int areas = 0; for (java.util.List<Edit.Area> l : s.areas.values()) areas += l.size();
            String c = Edit.selfCheck();
            LOG.info("[forgeward_routes] route editing: edit check {}, {} routes upgraded to v3 on load, {} no-go areas, history kept {} versions a route, editing ops {}",
                    c == null ? "ok" : c, s.upgraded, areas, Edit.HISTORY, "off");
            int co = 0; for (java.util.List<Store.Saved> l : s.routes.values()) for (Store.Saved x : l) if (x.meta.company != null) co++;
            String a = RouteEditApi.selfCheck();
            LOG.info("[forgeward_routes] 1.4.3 table API: api check {}, {} company routes, hooks: {}", a == null ? "ok" : a, co, RouteEditApi.hooks());
            // 1.4.4: the invisible walls Footing reads a full cell high, and how many of them this pack registers
            int reg = 0; for (String id : Footing.INVISIBLE_WALLS) if (net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(net.minecraft.resources.ResourceLocation.parse(id))) reg++;
            LOG.info("[forgeward_routes] 1.4.4 invisible walls: {} of {} registered ({}), rule {}", reg, Footing.INVISIBLE_WALLS.size(), String.join(", ", new java.util.TreeSet<>(Footing.INVISIBLE_WALLS)), Footing.testOldShell ? "OFF (control)" : "on");
            // 1.4.5: footing copies take chunks with getChunkNow only, so a chunk still generating is never waited for
            LOG.info("[forgeward_routes] 1.4.5 footing copies: chunks via getChunkNow only (a chunk not FULL now reads unloaded, never waited for), old wait {}",
                    SnapshotProbe.testOldChunkWait ? "ON (control)" : "off");
        });
    }

    private static void payloads(RegisterPayloadHandlersEvent e) {
        var r = e.registrar("2").optional();   // 2: version 2 routes (mode, recording, learned line)
        r.playToServer(Net.Save.TYPE, Net.Save.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) save(sp, p); });
        r.playToServer(Net.Op.TYPE, Net.Op.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) op(sp, p); });
        r.playToServer(Net.Learn.TYPE, Net.Learn.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) learn(sp, p); });
        r.playToClient(Net.Entry.TYPE, Net.Entry.CODEC, (p, ctx) -> ClientRoutes.entry(p));
        r.playToClient(Net.Gone.TYPE, Net.Gone.CODEC, (p, ctx) -> ClientRoutes.gone(p.id()));
        r.playToClient(Net.HomeAt.TYPE, Net.HomeAt.CODEC, (p, ctx) -> ClientRoutes.home(p));
        r.playToClient(Net.RouteMeta.TYPE, Net.RouteMeta.CODEC, (p, ctx) -> ClientRoutes.meta(p));
        r.playToClient(Net.NoGo.TYPE, Net.NoGo.CODEC, (p, ctx) -> ClientRoutes.areas(p));
        r.playToClient(Net.Saved.TYPE, Net.Saved.CODEC, (p, ctx) -> RoutesClient.onSaved(p));
        r.playToClient(Net.PackClips.TYPE, Net.PackClips.CODEC, (p, ctx) -> ClientRoutes.packClips(p));
        r.playToServer(Net.RideTo.TYPE, Net.RideTo.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp && !(testOldAskLimit && tooFast(sp))) RoughPlan.request(sp, p); });
        r.playToClient(Net.RoughLine.TYPE, Net.RoughLine.CODEC, (p, ctx) -> { if (FreeCut.owns(p.id())) FreeCut.onLine(p); else RideTo.onLine(p); });
        // 1.4.12 free cuts: a Wide route's ride asks for a quicker way to its far end first (answered with a RoughLine, ids apart from RideTo's)
        r.playToServer(Net.CutAsk.TYPE, Net.CutAsk.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) RoughPlan.requestCut(sp, p); });
        r.playToServer(Net.HitchAsk.TYPE, Net.HitchAsk.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) hitchAsk(sp, p); });
        r.playToClient(Net.HitchSpots.TYPE, Net.HitchSpots.CODEC, (p, ctx) -> HitchArrive.onSpots(p));
        r.playToServer(Net.HitchTie.TYPE, Net.HitchTie.CODEC, (p, ctx) -> { if (ctx.player() instanceof ServerPlayer sp) hitchTie(sp, p); });
        r.playToClient(Net.HitchTied.TYPE, Net.HitchTied.CODEC, (p, ctx) -> HitchArrive.onTied(p));
    }

    public static final double HITCH_RANGE = 32;
    /** An ask is answered only for a point this near the rider (the client asks ASK_AHEAD before the ride's end). */
    static final double HITCH_ASK_NEAR = 56;
    /** The client asks this far before the end of a ride (HitchArrive.ahead). */
    public static final double HITCH_ASK_AHEAD = 40;
    private static volatile HitchHook hitchHook;
    /** forgeward_hitching sets this at mod construction. */
    public static void setHitchHook(HitchHook h) { hitchHook = h; }
    static final boolean TESTENV = false;

    private static void hitchAsk(ServerPlayer sp, Net.HitchAsk m) {
        double[] out = new double[0];
        String why;
        if (hitchHook == null) why = "no posts jar";
        else if (!(sp.getVehicle() instanceof net.minecraft.world.entity.animal.horse.AbstractHorse)) why = "not riding";
        else if (Math.hypot(sp.getX() - m.x(), sp.getZ() - m.z()) > HITCH_ASK_NEAR) why = "asked too far from the rider";
        else { out = hitchHook.free(sp, m.x(), m.y(), m.z(), HITCH_RANGE, Net.HitchSpots.MAX); why = out.length == 6 && Double.isNaN(out[0]) ? "free but no room" : out.length > 6 && Double.isNaN(out[0]) ? (out.length / 6 - 1) + " free, another with no room" : (out.length / 6) + " free"; }
        if (TESTENV) LOG.info("[forgeward_routes] hitching ask {} from {} at {} {} {}: {}", m.id(), sp.getGameProfile().getName(), Math.round(m.x()), Math.round(m.y()), Math.round(m.z()), why);
        PacketDistributor.sendToPlayer(sp, new Net.HitchSpots(m.id(), out));
    }

    private static void hitchTie(ServerPlayer sp, Net.HitchTie m) {
        String r = hitchHook == null ? "no posts jar" : m.there() ? hitchHook.tie(sp, new net.minecraft.core.BlockPos(m.px(), m.py(), m.pz()), m.x(), m.y(), m.z())
                : hitchHook.held(sp, new net.minecraft.core.BlockPos(m.px(), m.py(), m.pz()));
        if (r == null) r = "not_reached";
        if (TESTENV) LOG.info("[forgeward_routes] hitching tie {} by {} at {} {} {}: {}", m.id(), sp.getGameProfile().getName(), m.px(), m.py(), m.pz(), r);
        PacketDistributor.sendToPlayer(sp, new Net.HitchTied(m.id(), r));
    }

    private static boolean tooFast(ServerPlayer p) {
        long now = p.server.getTickCount();
        Long last = lastSave.get(p.getUUID());
        if (last != null && now - last < 20) return true;
        lastSave.put(p.getUUID(), now);
        return false;
    }

    static String newId() { return Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE); }

    private static void save(ServerPlayer p, Net.Save m) {
        if (tooFast(p)) { refuse(p, "too_fast"); return; }
        Route route = Route.decode(m.data());
        if (route == null) { refuse(p, "bad"); return; }
        String name = m.name().strip();
        if (name.isEmpty() || name.length() > MAX_NAME) { refuse(p, "bad_name"); return; }
        Store s = Store.get(p.server);
        if (s.of(p.getUUID()).size() >= Store.MAX_PER_PLAYER) { refuse(p, "full"); return; }
        Store.Saved e = add(s, p, name, p.getGameProfile().getName(), p.level().dimension().location().toString(), m.data(), new byte[0],
                Net.WIDE.equals(m.mode()) ? Net.WIDE : Net.TRAIL, Math.max(0, m.ticks()));
        saved++;
        LOG.info("[forgeward_routes] saved \"{}\" for {}: {} points, {} bytes, {} blocks, {}, {} ticks; saved this run {}, refused {}",
                name, p.getGameProfile().getName(), route.size(), m.data().length, Math.round(route.length), e.mode, e.recTicks, saved, refused);
        reply(p, true, "saved", e.name);
    }

    static Store.Saved add(Store s, ServerPlayer p, String name, String by, String dim, byte[] data, byte[] orig, String mode, int recTicks) {
        Store.Saved e = new Store.Saved();
        e.id = newId(); e.name = name; e.by = by; e.dim = dim; e.data = data; e.orig = orig; e.mode = mode; e.recTicks = recTicks;
        Route line = Route.decode(data);
        if (line != null && line.size() > 1) e.meta = Edit.Meta.upgrade(line, mode);
        s.of(p.getUUID()).add(e);
        s.setDirty();
        send(p, e.entry(false));
        return e;
    }

    private static void op(ServerPlayer p, Net.Op m) {
        Store s = Store.get(p.server);
        List<Store.Saved> mine = s.of(p.getUUID());
        switch (m.op()) {
            case "list" -> {
                boolean first = true;
                for (Store.Saved e : mine) { send(p, e.entry(first)); first = false; sendMeta(p, e); }
                sendAreas(p, s);
                if (first) send(p, new Net.Entry(true, "", "", "", "", new byte[0]));
                CompoundTag h = s.homes.get(p.getUUID());
                if (h == null) send(p, new Net.HomeAt(false, 0, 0, 0, ""));
                else send(p, new Net.HomeAt(true, h.getDouble("x"), h.getDouble("y"), h.getDouble("z"), h.getString("dim")));
                sendPackClips(p, s);
            }
            case "mark" -> EditOps.mark(p, find(mine, m.id()), m.arg());
            case "rename" -> {
                Store.Saved e = find(mine, m.id());
                String name = m.arg().strip();
                if (e == null) return;
                if (name.isEmpty() || name.length() > MAX_NAME) { refuse(p, "bad_name"); return; }
                e.name = name;
                s.setDirty();
                send(p, e.entry(false));
                reply(p, true, "renamed", name);
            }
            case "delete" -> {
                Store.Saved e = find(mine, m.id());
                if (e == null) return;
                mine.remove(e);
                s.setDirty();
                send(p, new Net.Gone(e.id));
                LOG.info("[forgeward_routes] {} deleted \"{}\"", p.getGameProfile().getName(), e.name);
                reply(p, true, "deleted", e.name);
            }
            case "mode" -> {
                Store.Saved e = find(mine, m.id());
                if (e == null) return;
                e.meta.push("before: mode " + m.arg(), e.data, System.currentTimeMillis());
                e.mode = Net.WIDE.equals(m.arg()) ? Net.WIDE : Net.TRAIL;
                for (Edit.Stretch st : e.meta.stretches) st.learn = Net.WIDE.equals(e.mode);
                s.setDirty();
                send(p, e.entry(false));
                LOG.info("[forgeward_routes] {} set \"{}\" to {}", p.getGameProfile().getName(), e.name, e.mode);
                reply(p, true, "mode_" + e.mode, e.name);
            }
            case "reset" -> {
                Store.Saved e = find(mine, m.id());
                if (e == null || e.orig.length == 0) return;
                e.meta.push("before: back to the recording", e.data, System.currentTimeMillis());
                e.data = e.orig; e.orig = new byte[0]; e.bestF = 0; e.bestR = 0;
                s.setDirty();
                send(p, e.entry(false));
                LOG.info("[forgeward_routes] {} put \"{}\" back to its recording", p.getGameProfile().getName(), e.name);
                reply(p, true, "reset", e.name);
            }
            case "undo" -> {      // 1.4.11: the route screen's "Undo last change": one kept change back each press
                Store.Saved e = find(mine, m.id());
                if (e == null) return;
                if (stepBack(p, s, e)) reply(p, true, "undone", e.name + "|" + e.meta.history.size());
                else reply(p, false, "nothing_to_undo", e.name);
            }
            case "arrival" -> {   // 1.4.9: the route screen's "On arrival" button
                Store.Saved e = find(mine, m.id());
                if (e == null || !Net.ARRIVALS.contains(m.arg())) return;
                e.meta.arrival = Net.ARRIVE_POST.equals(m.arg()) ? null : m.arg();
                s.setDirty();
                sendMeta(p, e);
                LOG.info("[forgeward_routes] {} set \"{}\" to {} on arrival", p.getGameProfile().getName(), e.name, e.meta.arrival());
            }
            case "arrive_off" -> ArriveOff.getOff(p, "stay".equals(m.arg()));   // 1.4.9: a route set to get off (and Stay) arrived
            case "share" -> share(p, find(mine, m.id()));
            case "add" -> addFromClipboard(p, s, m.arg());
            case "sethome" -> setHome(p, s);
            case "packclips" -> sendPackClips(p, s);
            default -> { }
        }
    }

    /** Home is a spot: where the player or their horse stands now. One each, with the world. */
    private static void setHome(ServerPlayer p, Store s) {
        if (tooFast(p)) { refuse(p, "too_fast"); return; }
        var at = p.getRootVehicle();
        String dim = p.level().dimension().location().toString();
        CompoundTag h = new CompoundTag();
        h.putDouble("x", at.getX()); h.putDouble("y", at.getY()); h.putDouble("z", at.getZ()); h.putString("dim", dim);
        s.homes.put(p.getUUID(), h);
        s.setDirty();
        send(p, new Net.HomeAt(true, at.getX(), at.getY(), at.getZ(), dim));
        LOG.info("[forgeward_routes] {} set Home", p.getGameProfile().getName());
        reply(p, true, "home_set", "");
    }

    static Store.Saved find(List<Store.Saved> l, String id) {
        for (Store.Saved e : l) if (e.id.equals(id)) return e;
        return null;
    }

    /** Writes a route onto an empty clipboard. The route stays on the sharer's list; the clipboard is a copy to hand over. */
    static void share(ServerPlayer p, Store.Saved e) {
        if (e == null) return;
        if (tooFast(p)) { refuse(p, "too_fast"); return; }
        var inv = p.getInventory();
        ItemStack blank = ItemStack.EMPTY;
        for (int i = 0; i < inv.getContainerSize() && blank.isEmpty(); i++) if (Carrier.blank(inv.getItem(i))) blank = inv.getItem(i);
        boolean packed = blank.isEmpty() && FwCarried.count(p, Carrier::blank) > 0;
        if (blank.isEmpty() && !packed) { refuse(p, "no_clipboard"); return; }
        Route route = Route.decode(e.data);
        if (route == null) { refuse(p, "bad"); return; }
        if (packed) {
            boolean[] done = {false};
            FwCarried.edit(p, st -> !done[0] && Carrier.blank(st), st -> { done[0] = true; st.setCount(1); writeOn(st, e, route); });
            packedShares++;
        } else {
            ItemStack one = blank.split(1);
            writeOn(one, e, route);
            if (!inv.add(one)) p.drop(one, false);
        }
        LOG.info("[forgeward_routes] {} wrote \"{}\" on a clipboard{}", p.getGameProfile().getName(), e.name, packed ? " in the pack" : "");
        reply(p, true, "shared", e.name);
    }

    public static int packedShares, packedAdds;
    static final String PACK = "pack:";

    /** The server checks the route again on add. */
    static String packKey(CompoundTag t) { return Integer.toHexString(Arrays.hashCode(t.getByteArray("data"))); }

    /** The route clipboards in this player's pack that aren't theirs yet, to the client's list (empty clears it). Read only. */
    static void sendPackClips(ServerPlayer p, Store s) {
        CompoundTag out = new CompoundTag();
        net.minecraft.nbt.ListTag l = new net.minecraft.nbt.ListTag();
        List<Store.Saved> mine = s.of(p.getUUID());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (ItemStack st : FwCarried.stacks(p)) {
            CompoundTag t = Carrier.read(st);
            if (t == null) continue;
            byte[] d = t.getByteArray("data");
            if (Route.decode(d) == null) continue;
            boolean known = false;
            for (Store.Saved e : mine) known |= Arrays.equals(e.data, d) || Arrays.equals(e.recording(), d);
            if (known || !seen.add(packKey(t))) continue;
            CompoundTag r = new CompoundTag();
            r.putString("key", PACK + packKey(t));
            r.putString("name", t.getString("name"));
            r.putString("by", t.getString("by"));
            l.add(r);
        }
        out.put("rows", l);
        send(p, new Net.PackClips(out));
    }

    private static void writeOn(ItemStack one, Store.Saved e, Route route) {
        CompoundTag t = new CompoundTag();
        t.putString("name", e.name);
        t.putString("by", e.by);
        t.putString("dim", e.dim);
        t.putByteArray("data", e.data);
        // A copy carries the learned line and the recording, so the other player gets the best version and can still go back.
        if (e.orig.length > 0) t.putByteArray("orig", e.orig);
        t.putString("mode", e.mode);
        t.putInt("rec_ticks", e.recTicks);
        CustomData.update(DataComponents.CUSTOM_DATA, one, c -> c.put(Carrier.TAG, t));
        one.set(DataComponents.CUSTOM_NAME, Component.literal("Route: " + e.name).withStyle(st -> st.withItalic(false)));
        one.set(AllDataComponents.CLIPBOARD_CONTENT, new ClipboardContent(ClipboardOverrides.ClipboardType.WRITTEN, List.of(List.of(
                new ClipboardEntry(false, Component.literal(e.name)),
                new ClipboardEntry(false, Component.literal(String.format("%,d blocks", Math.round(route.length)))),
                new ClipboardEntry(false, Component.literal("Ridden by " + e.by)))), true, 0, Optional.empty()));
    }

    /** Takes a route off a clipboard the player carries. The clipboard stays as it is, so it can be passed on. */
    static void addFromClipboard(ServerPlayer p, Store s, String slot) {
        if (tooFast(p)) { refuse(p, "too_fast"); return; }
        CompoundTag t = null;
        boolean packed = slot.startsWith(PACK);
        if (packed) {   // one in a pack pocket, found by its key (pocket order can change between the list and the click)
            String k = slot.substring(PACK.length());
            for (ItemStack st : FwCarried.stacks(p)) { CompoundTag c = Carrier.read(st); if (c != null && packKey(c).equals(k)) { t = c; break; } }
        } else {
            int i;
            try { i = Integer.parseInt(slot); } catch (NumberFormatException x) { return; }
            if (i < 0 || i >= p.getInventory().getContainerSize()) return;
            t = Carrier.read(p.getInventory().getItem(i));
        }
        if (t == null) { refuse(p, "bad"); return; }
        byte[] data = t.getByteArray("data");
        if (Route.decode(data) == null) { refuse(p, "bad"); return; }
        String name = t.getString("name").strip();
        if (name.isEmpty() || name.length() > MAX_NAME) { refuse(p, "bad_name"); return; }
        byte[] orig = t.getByteArray("orig");
        if (orig.length > 0 && Route.decode(orig) == null) orig = new byte[0];
        byte[] rec = orig.length > 0 ? orig : data;
        List<Store.Saved> mine = s.of(p.getUUID());
        for (Store.Saved e : mine) if (Arrays.equals(e.data, data) || Arrays.equals(e.recording(), rec)) { refuse(p, "already"); return; }
        if (mine.size() >= Store.MAX_PER_PLAYER) { refuse(p, "full"); return; }
        add(s, p, name, t.getString("by"), t.getString("dim"), data, orig, Net.WIDE.equals(t.getString("mode")) ? Net.WIDE : Net.TRAIL, Math.max(0, t.getInt("rec_ticks")));
        LOG.info("[forgeward_routes] {} added \"{}\" from a clipboard{}", p.getGameProfile().getName(), name, packed ? " in the pack" : "");
        if (packed) { packedAdds++; sendPackClips(p, s); }
        reply(p, true, "added", name);
    }

    /**
     * A Wide route learns: after a clean, quicker ride the line the horse took becomes the route, free to drift. The recording
     * stays as the one "go back to my recording". Trail routes are locked and never learn.
     */
    public static boolean testOldEnds;
    public static boolean testOldLearnUndo;
    public static boolean testOldAskLimit;

    private static void learn(ServerPlayer p, Net.Learn m) {
        if (tooFast(p)) return;
        Store s = Store.get(p.server);
        Store.Saved e = find(s.of(p.getUUID()), m.id());
        // The anchor is the recording, never the learned line: a line that had already crept would otherwise pass its own creep on.
        Route rec = e == null ? null : Route.decode(e.recording()), line = Route.decode(m.data());
        if (m.ticks() == Net.DETOUR) { detour(p, s, e, rec, line, m); return; }
        String why = e == null ? "no such route" : !EditOps.learnsAnywhere(e) ? "every stretch is locked" : line == null || rec == null || line.size() < 2 ? "bad line" : m.ticks() <= 0 ? "no time" : null;
        byte[] pinned = null;
        boolean oldEnds = testOldEnds && TESTENV;
        if (why == null) {
            int best = m.reverse() ? e.bestR : e.bestF;
            if (best <= 0) best = e.recTicks;
            if (best > 0 && m.ticks() >= best) why = "not quicker (" + m.ticks() + " ticks, best " + best + ")";
            // It must still join the same two ends: a learned line can drift, not wander off to somewhere else.
            else if (line.endsOff(oldEnds ? Route.decode(e.data) : rec) > 8) why = "its ends moved";
            else if (oldEnds) pinned = m.data();
            else {
                line = line.withEnds(rec);
                line = EditOps.mergeLearned(e, Route.decode(e.data), line);
                pinned = line.encode();
                if (pinned.length > Route.MAX_BYTES || Route.decode(pinned) == null) why = "bad line";
            }
        }
        if (why != null) { LOG.info("[forgeward_routes] learn refused for {}: {}", p.getGameProfile().getName(), why); return; }
        Route before = Route.decode(e.data);
        int bestBefore = m.reverse() ? e.bestR : e.bestF;
        if (bestBefore <= 0) bestBefore = e.recTicks;
        if (e.orig.length == 0) e.orig = e.data;
        e.prev = testOldLearnUndo && TESTENV ? new byte[0] : e.data;
        e.meta.push("before: learned a quicker line", e.data, System.currentTimeMillis());
        e.data = pinned;
        if (m.reverse()) e.bestR = m.ticks(); else e.bestF = m.ticks();
        s.setDirty();
        send(p, e.entry(false));
        RouteEditApi.changed(e);   // 1.4.3: the map's viewers refresh
        int held = Wear.hold(p.server, e.dim, before, line);
        LOG.info("[forgeward_routes] \"{}\" learned a quicker line for {}: {} points, {} blocks, {} ticks {}; {} blocks held from wearing for {} rides", e.name, p.getGameProfile().getName(), line.size(),
                Math.round(line.length), m.ticks(), m.reverse() ? "to start" : "to end", held, Wear.HOLD_RIDES);
        long shorter = before == null ? 0 : Math.round(before.length - line.length);
        if (e.prev.length == 0) reply(p, true, "learned", e.name);
        else if (shorter >= 1) reply(p, true, "improved", e.name + "|" + shorter + "|" + e.id);
        else reply(p, true, "improved_quicker", e.name + "|" + Math.max(1, Math.round((bestBefore - m.ticks()) / 20.0)) + "|" + e.id);
    }

    /**
     * It must keep the same two ends and come out shorter. The line before it is kept for one undo; the recording stays as "go
     * back to my recording".
     */
    private static void detour(ServerPlayer p, Store s, Store.Saved e, Route rec, Route line, Net.Learn m) {
        // As 1.1.3's learn: the 8-block check is against the recording, and the spliced line keeps the recording's two ends exactly.
        Route now = e == null ? null : Route.decode(e.data);
        String why = e == null ? "no such route" : !EditOps.learnsAnywhere(e) ? "every stretch is locked" : line == null || now == null || rec == null || line.size() < 2 ? "bad line"
                : line.endsOff(rec) > 8 ? "its ends moved" : null;
        byte[] pinned = null;
        if (why == null) {
            line = line.withEnds(rec);
            line = EditOps.mergeLearned(e, now, line);
            pinned = line.encode();
            if (pinned.length > Route.MAX_BYTES || Route.decode(pinned) == null) why = "bad line";
            else if (line.length >= now.length - 1) why = "not shorter (" + Math.round(line.length) + " against " + Math.round(now.length) + ")";
        }
        if (why != null) { LOG.info("[forgeward_routes] detour refused for {}: {}", p.getGameProfile().getName(), why); return; }
        long shorter = Math.round(now.length - line.length);
        int held = Wear.hold(p.server, e.dim, now, line);
        LOG.info("[forgeward_routes] the detour's stretch: {} blocks held from wearing for {} rides", held, Wear.HOLD_RIDES);
        e.prev = e.data;
        if (e.orig.length == 0) e.orig = e.data;
        e.meta.push("before: learned a detour", e.data, System.currentTimeMillis());
        e.data = pinned;
        s.setDirty();
        send(p, e.entry(false));
        RouteEditApi.changed(e);   // 1.4.3: the map's viewers refresh
        LOG.info("[forgeward_routes] \"{}\" learned a detour for {}: {} blocks shorter, {} points", e.name, p.getGameProfile().getName(), shorter, line.size());
        reply(p, true, "improved", e.name + "|" + shorter + "|" + e.id);
    }

    /**
     * 1.4.11: undo the newest kept change (a learned line, a detour, an edit, a roll back), restoring its line, stretches and stops. Each call
     * steps one further back, to the oldest kept version; the recording stays apart as "Back to recording". Undo itself isn't kept as a change,
     * so stepping back never loops. False when nothing is kept.
     */
    static boolean stepBack(ServerPlayer p, Store s, Store.Saved e) {
        if (e == null || e.meta.history.isEmpty()) return false;
        Edit.Version v = e.meta.history.remove(e.meta.history.size() - 1);
        if (v.data.length == 0 || Route.decode(v.data) == null) { s.setDirty(); return false; }
        e.data = v.data;
        e.meta.stretches.clear(); for (Edit.Stretch x : v.stretches) e.meta.stretches.add(x.copy());
        e.meta.stops.clear(); for (Edit.Stop x : v.stops) e.meta.stops.add(x.copy());
        e.prev = new byte[0];
        if (e.orig.length > 0 && java.util.Arrays.equals(e.data, e.orig)) e.orig = new byte[0];
        e.bestF = 0; e.bestR = 0;
        s.setDirty();
        send(p, e.entry(false));
        sendMeta(p, e);
        RouteEditApi.changed(e);
        undone++;
        LOG.info("[forgeward_routes] {} undid \"{}\" on \"{}\"; {} earlier change(s) kept", p.getGameProfile().getName(), v.note, e.name, e.meta.history.size());
        return true;
    }

    public static long undone;

    /** /forgeward_routes undo <id>: the chat line's [undo]. 1.4.11: steps back one kept change (it was the one undo of the last learn). */
    static int undo(ServerPlayer p, String id) {
        Store s = Store.get(p.server);
        Store.Saved e = find(s.of(p.getUUID()), id);
        if (e != null && stepBack(p, s, e)) { reply(p, true, "undone", e.name + "|" + e.meta.history.size()); return 1; }
        if (e == null || e.prev.length == 0) { reply(p, false, "bad", ""); return 0; }
        e.meta.push("before: undo", e.data, System.currentTimeMillis());
        e.data = e.prev; e.prev = new byte[0];
        if (java.util.Arrays.equals(e.data, e.orig)) e.orig = new byte[0];
        e.bestF = 0; e.bestR = 0;
        s.setDirty();
        send(p, e.entry(false));
        LOG.info("[forgeward_routes] {} undid the last change to \"{}\"", p.getGameProfile().getName(), e.name);
        reply(p, true, "undone", e.name);
        return 1;
    }

    private static void refuse(ServerPlayer p, String why) {
        refused++;
        LOG.info("[forgeward_routes] refused for {}: {}", p.getGameProfile().getName(), why);
        reply(p, false, why, "");
    }

    private static void reply(ServerPlayer p, boolean ok, String key, String arg) { send(p, new Net.Saved(ok, key, arg)); }

    /** Every send answers something this client asked, and hasChannel still guards it. */
    static void sendMeta(ServerPlayer p, Store.Saved e) {
        CompoundTag t = e.meta.save();
        t.putInt("undos", e.meta.history.size());   // 1.4.11: how many changes the route screen can undo (the versions stay on the server)
        t.remove("history");
        send(p, new Net.RouteMeta(e.id, t));
    }

    static void sendAreas(ServerPlayer p, Store s) {
        CompoundTag t = new CompoundTag();
        net.minecraft.nbt.ListTag l = new net.minecraft.nbt.ListTag();
        String own = p.getUUID().toString();
        for (Edit.Area a : s.areasOf(own)) l.add(a.sendTag(own));
        java.util.Set<String> cos = new java.util.LinkedHashSet<>();
        for (Store.Saved e : s.of(p.getUUID())) if (e.meta.company != null) cos.add(e.meta.company.toString());
        for (String c : cos) for (Edit.Area a : s.areasOf(c)) l.add(a.sendTag(c));
        t.put("areas", l);
        send(p, new Net.NoGo(t));
    }

    static void send(ServerPlayer p, net.minecraft.network.protocol.common.custom.CustomPacketPayload m) {
        if (p.connection != null && p.connection.hasChannel(m.type())) PacketDistributor.sendToPlayer(p, m);
    }
}
