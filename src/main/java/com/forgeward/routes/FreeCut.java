package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 1.4.12 free cuts on Wide routes. <p> Starting a Wide route (from its end or anywhere along it, 1.4.13), the client first asks
 * the server for a quicker way to the far end (RoughPlan.requestCut: the rough plan over generated land, with this route's own
 * line no pull). If one comes back clearly shorter, the horse rides that line under the route's own id, so the ride is the
 * route's: its arrival option, and learning. Ridden whole, clean and quicker than the route's best, it is learned and saved at
 * once ("Route improved, N blocks shorter"), and the route screen's undo steps back over it like any change (1.4.11). Otherwise,
 * or with no answer within WAIT_TICKS, the saved line is ridden as before. <p> Trail routes stay as drawn. 1.4.14: a route with
 * stops or stretches cuts leg by leg: each leg between stops may take its own cut, a leg in a locked or Trail stretch keeps its
 * line, and the stops stay where the legs meet (RoughPlan's CutChain). A cut that meets a dead end rides back out along its own
 * tracks and asks again (RideTo, as a ride to the route's far end), and says so.
 */
public final class FreeCut {
    private FreeCut() {}

    /** Ids apart from RideTo's (which count up from 1), so one RoughLine handler can tell them apart. */
    static final int ID_BASE = 1 << 24;
    /**
     * A ride started within this of the route's end covers the whole route, so its cut can be learned. 1.4.13: a ride started
     * anywhere else along the route still takes a cut to the far end; it just isn't learned (it skipped part of the route). The
     * 1.4.12 floor of 48 blocks for a route is gone: the server's 16-block, 10% test is the only bar.
     */
    static final double START_NEAR = 6;
    /** How long the horse waits for the answer before it rides the saved line, per leg that may cut (1.4.14: legs are planned in turn). */
    static final int WAIT_TICKS = 100;

    private static int nextId = ID_BASE;
    private static int waitId = -1, waited, waitFor = WAIT_TICKS;
    private static double savedLeft;
    private static ClientRoutes.Item item;
    private static boolean toStart, fromPart;
    public static String lastAnswer = "";
    public static Route lastCut;

    static boolean owns(int id) { return id >= ID_BASE; }
    public static boolean waiting() { return waitId >= 0; }

    /** Ride a saved route: a Wide route that can cut asks for a cut first; anything else starts at once. */
    static void ride(Minecraft mc, ClientRoutes.Item it, boolean toStart) {
        String no = whyNot(mc, it, toStart);
        if (no != null) {
            if (!no.isEmpty()) Routes.LOG.info("[forgeward_routes] free cut: not asked for \"{}\" ({})", it.name, no);
            waitId = -1;
            Replay.start(mc, it.id, it.name, it.route, toStart);
            return;
        }
        if (Replay.active()) Replay.end("user", false);
        AutoRide.end("route", true);
        item = it; FreeCut.toStart = toStart;
        fromPart = partWay(mc, it, toStart);
        var v = mc.player.getControlledVehicle();
        double[] near = Follower.nearest(it.route, v.getX(), v.getY(), v.getZ());
        savedLeft = toStart ? near[0] : it.route.length - near[0];
        Edit.Meta meta = ClientRoutes.metaOf(it.id);
        int legs = 1;
        if (meta != null && (!meta.stretches.isEmpty() || !meta.stops.isEmpty())) {
            legs = 0;
            for (double[] l : Edit.cutLegs(meta, it.route, near[0], toStart)) if (l[2] > 0 && Math.abs(l[1] - l[0]) > RoughPlan.CUT_MIN) legs++;
            if (legs == 0) {
                Routes.LOG.info("[forgeward_routes] free cut: not asked for \"{}\" (no leg ahead may cut: locked, Trail or too short to gain)", it.name);
                Replay.start(mc, it.id, it.name, it.route, toStart);
                return;
            }
        }
        waitFor = WAIT_TICKS * legs;
        waitId = nextId++; waited = 0; lastAnswer = "asked"; lastCut = null;
        PacketDistributor.sendToServer(new Net.CutAsk(waitId, it.id, toStart));
        Routes.LOG.info("[forgeward_routes] free cut: asked for a quicker way along \"{}\" {} (request {}), {} blocks saved", it.name, toStart ? "to start" : "to end", waitId, Math.round(it.route.length));
    }

    /** "" = no cut and nothing worth logging; null = ask. */
    private static String whyNot(Minecraft mc, ClientRoutes.Item it, boolean toStart) {
        if (!it.wide()) return "";
        if (!RoutesClient.FREE_CUTS.get()) return "off in the client config";
        if (mc.player == null || !(mc.player.getControlledVehicle() instanceof AbstractHorse h)) return "";
        if (mc.getConnection() == null || !mc.getConnection().hasChannel(Net.CutAsk.TYPE)) return "the server has no free cuts";
        if (it.route == null) return "";
        return null;
    }

    /** The ride starts away from the route's own end: its cut is ridden but not learned. */
    private static boolean partWay(Minecraft mc, ClientRoutes.Item it, boolean toStart) {
        Route r = it.route;
        if (r == null || mc.player == null || mc.player.getControlledVehicle() == null) return false;
        double[] s = r.at(toStart ? r.length : 0);
        return Math.hypot(mc.player.getControlledVehicle().getX() - s[0], mc.player.getControlledVehicle().getZ() - s[2]) > START_NEAR;
    }

    /** Client tick: no answer in time rides the saved line. */
    static void tick() {
        if (waitId < 0 || ++waited < waitFor) return;
        Routes.LOG.info("[forgeward_routes] free cut: no answer for \"{}\" (request {}) in {} s; riding the saved line", item.name, waitId, waitFor / 20);
        lastAnswer = "no_answer";
        waitId = -1;
        Replay.start(Minecraft.getInstance(), item.id, item.name, item.route, toStart);
    }

    static void onLine(Net.RoughLine m) {
        if (m.id() != waitId) { Routes.LOG.info("[forgeward_routes] free cut: an answer to an older ask ({}), not the one waited for", m.id()); return; }
        waitId = -1;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !(mc.player.getControlledVehicle() instanceof AbstractHorse) || Replay.active() || RideTo.busy()) {
            lastAnswer = "dropped";
            Routes.LOG.info("[forgeward_routes] free cut: the answer came after the rider got off or started another ride; dropped");
            return;
        }
        ClientRoutes.Item it = ClientRoutes.byId(item.id);
        if (it == null) { lastAnswer = "gone"; return; }
        Route cut = m.ok() ? Route.decode(m.data()) : null;
        if (cut == null) {
            lastAnswer = "saved_line: " + (m.why().isEmpty() ? "no line" : m.why());
            Routes.LOG.info("[forgeward_routes] free cut: none for \"{}\" ({}); riding the saved line", it.name, lastAnswer);
            Replay.start(mc, it.id, it.name, it.route, toStart);
            return;
        }
        lastCut = cut;
        lastAnswer = "cut";
        // The rough line runs from the horse to the far end; the route keeps its lines start to end, so a ride to the start is the line turned round.
        Route forward = toStart ? cut.reversed() : cut;
        Routes.LOG.info("[forgeward_routes] free cut: riding \"{}\" a quicker way, {} blocks against the saved {}", it.name, Math.round(cut.length), Math.round(savedLeft));
        if (Replay.startCut(mc, it.id, it.name, forward, toStart, fromPart))
            RoutesClient.say(net.minecraft.network.chat.Component.translatable(Routes.MOD_ID + ".cut.go", it.name, Math.max(1, Math.round(savedLeft - cut.length))));
    }

    /**
     * The cut ran into a dead end: ride back out and on to the route's far end as a ride to a place (RideTo's back-out and
     * re-ask). 1.4.14: with a stop still ahead (stop, its position), ride on to that stop instead; there the route goes on from
     * the stop, which holds the horse for its wait first, and its later legs may cut again.
     */
    static void blocked(String id, String name, Route forward, boolean toStart, double[] stop) {
        if (stop != null) {
            Routes.LOG.info("[forgeward_routes] free cut: no way on along the cut of \"{}\"; riding back out and on to its next stop", name);
            RideTo.cutBlocked(name, stop[0], stop[1], stop[2], () -> resumeAt(id, toStart));
            return;
        }
        double[] e = forward.at(toStart ? 0 : forward.length);
        Routes.LOG.info("[forgeward_routes] free cut: no way on along the cut of \"{}\"; riding back out to try another way", name);
        RideTo.cutBlocked(name, e[0], e[1], e[2], null);
    }

    /** At the stop after a blocked cut: the route goes on from here, its stop first. */
    private static void resumeAt(String id, boolean toStart) {
        Minecraft mc = Minecraft.getInstance();
        ClientRoutes.Item it = ClientRoutes.byId(id);
        if (it == null || it.route == null) { Routes.LOG.info("[forgeward_routes] free cut: at the stop, but the route is gone"); return; }
        Routes.LOG.info("[forgeward_routes] free cut: at the next stop of \"{}\"; going on along the route from it", it.name);
        Replay.stopHere = true;
        ride(mc, it, toStart);
    }
}
