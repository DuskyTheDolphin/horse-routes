package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * On a dead end it rides back out along its own tracks and asks again from there, keeping out of the spot it was refused at, up
 * to REPLANS times, then stops and says why.
 */
public final class RideTo {
    private RideTo() {}

    public static final String P2P_ID = "p2p";
    public static final int REPLANS = 3;
    public static String lastAnswer = "";
    public static int lastReplans;
    public static Route lastLine;
    public static int lastId;
    public static final int ANSWER_WAIT_TICKS = 20 * 60;
    private static int nextId = 1, waitTicks;
    public static boolean testOldHomeRoutesOnly;

    /** 1.3.0: the Home key when no route reaches (or no Home is set): ride there over open land. False = the old refusal stands. */
    static boolean homeOverLand(Minecraft mc, Net.HomeAt h) {
        if (RoutesClient.TEST && testOldHomeRoutesOnly) return false;
        return h != null ? go(mc, "Home", h.x(), h.y(), h.z(), false) : go(mc, "Home", 0, 0, 0, true);
    }

    private static String label = "";
    private static double tx, ty, tz;
    private static boolean home, waiting;
    private static int replans;
    static final double AVOID_AHEAD = 6, AVOID_R = 6;
    public static final String BACK_ID = "p2p_back";
    static final double BACK_MIN = 12, BACK_MAX = 40;
    public static boolean testOldBackOut;
    private static boolean backing;
    public static String lastBackOut = "";
    public static int lastBackTicks = -1;
    private static final java.util.List<double[]> avoid = new java.util.ArrayList<>();
    /**
     * 1.3.6: the tracks to ride back on were the last ride's alone, so a re-ask that stuck within 3 blocks of where it began had
     * none ("no tracks to ride back on"), though the go had ridden in.
     */
    private static final java.util.List<double[]> goPath = new java.util.ArrayList<>();
    private static int backCut = -1;
    public static boolean testOldGoTracks;
    public static double[] lastAvoid = new double[0];

    private static void say(String key, Object... args) { RoutesClient.say(Component.translatable(Routes.MOD_ID + ".p2p." + key, args)); }

    /** Ride to a place: x, y, z (a waypoint), or home = the server's Home for me. */
    public static boolean go(Minecraft mc, String name, double x, double y, double z, boolean toHome) {
        LocalPlayer p = mc.player;
        if (p == null || !(p.getControlledVehicle() instanceof AbstractHorse)) { lastAnswer = "ride_first"; RoutesClient.say(Component.translatable(Routes.MOD_ID + ".list.ride_first")); return false; }
        if (mc.getConnection() != null && !mc.getConnection().hasChannel(Net.RideTo.TYPE)) { lastAnswer = "no_server"; say("no_server"); return false; }
        resume = null;
        label = name; tx = x; ty = y; tz = z; home = toHome; replans = 0; avoid.clear(); backing = false; lastBackOut = ""; goPath.clear(); backCut = -1; lastBackTicks = -1;
        ask();
        return true;
    }

    private static void ask() {
        waiting = true;
        waitTicks = 0;
        lastAnswer = "asked";
        lastId = nextId++;
        double[] a = new double[avoid.size() * 3];
        for (int i = 0; i < avoid.size(); i++) { a[i * 3] = avoid.get(i)[0]; a[i * 3 + 1] = avoid.get(i)[1]; a[i * 3 + 2] = avoid.get(i)[2]; }
        lastAvoid = a;
        PacketDistributor.sendToServer(new Net.RideTo(lastId, label, tx, ty, tz, home, a));
        Routes.LOG.info("[forgeward_routes] point-to-point: asked for the way to {} (request {}){}{}", label, lastId, replans > 0 ? " again (" + replans + " of " + REPLANS + ")" : "",
                avoid.isEmpty() ? "" : ", keeping out of " + avoid.size() + " stuck spot" + (avoid.size() == 1 ? "" : "s") + " (r " + Math.round(AVOID_R) + (RoutesClient.TEST && testOldBackOut ? ", " + Math.round(AVOID_AHEAD) + " on along the line)" : ", each on the spot it was refused at)"));
    }

    /** Client tick: an ask the server hasn't answered in a minute ends, and says so. */
    static void tick() {
        if (!waiting || ++waitTicks < ANSWER_WAIT_TICKS) return;
        waiting = false;
        lastAnswer = "no_answer";
        Routes.LOG.info("[forgeward_routes] point-to-point: no answer for {} (request {}) in {} s", label, lastId, ANSWER_WAIT_TICKS / 20);
        say("why.no_answer");
    }

    public static void forgetForTest() { waiting = false; backing = false; pending = false; }

    static void onLine(Net.RoughLine m) {
        if (!waiting || m.id() != lastId) { Routes.LOG.info("[forgeward_routes] point-to-point: an answer to an older request ({}, {}: {}), not the one waited for", m.id(), m.label(), m.ok() ? "a line" : m.why()); return; }
        waiting = false;
        Minecraft mc = Minecraft.getInstance();
        Route r = m.ok() ? Route.decode(m.data()) : null;
        lastLine = r;
        if (r == null) {
            String why = m.why().isEmpty() ? "no_way" : m.why();
            lastAnswer = why;
            String[] a = why.split("\\|");
            Routes.LOG.info("[forgeward_routes] point-to-point: no way to {} (request {}): {}", label, m.id(), why);
            say("why." + a[0], a.length > 1 ? a[1] : "");
            return;
        }
        lastAnswer = m.nearest() ? "nearest" : "go";
        Routes.LOG.info("[forgeward_routes] point-to-point: riding to {} (request {}){}, {} blocks, {} points", label, m.id(), m.nearest() ? " (the nearest reachable point)" : "", Math.round(r.length), r.size());
        if (Replay.start(mc, P2P_ID, label, r, false)) say(m.nearest() ? "nearest" : "go", label, Math.round(r.length));
    }

    /** Replay ended blocked on a point-to-point ride: back out and plan again from here, up to REPLANS times, then say why. */
    static void blocked() {
        pending = false;
        lastReplans = replans;
        if (replans >= REPLANS) {
            lastAnswer = "gave_up";
            Routes.LOG.info("[forgeward_routes] point-to-point: gave up on {} after {} new plans", label, replans);
            say("gave_up", label, REPLANS);
            return;
        }
        replans++;
        lastReplans = replans;
        Minecraft mc = Minecraft.getInstance();
        double[] at = Replay.lastRefusedAt;
        if (!(RoutesClient.TEST && testOldBackOut) && at != null) {
            avoid.add(new double[] {at[0], at[1], AVOID_R});
            Route back;
            if (RoutesClient.TEST && testOldGoTracks) back = Replay.tracksBack(BACK_MIN, at, AVOID_R + 2, BACK_MAX);
            else { Replay.tracksInto(goPath); int[] cut = {-1}; back = Replay.backAlong(goPath, BACK_MIN, at, AVOID_R + 2, BACK_MAX, cut); backCut = back == null ? -1 : cut[0]; }
            if (back != null) {
                lastBackOut = "rode back " + Math.round(back.length) + " blocks";
                Routes.LOG.info("[forgeward_routes] point-to-point: no way on to {}; riding back out along its own tracks, {} blocks, then asking again ({} of {}), keeping out of the spot it was refused at (r {})",
                        label, Math.round(back.length), replans, REPLANS, Math.round(AVOID_R));
                say("back_out", replans, REPLANS);
                backing = true;
                if (Replay.start(mc, BACK_ID, label, back, false)) return;
                backing = false;
                lastBackOut = "couldn't start the ride back";
            } else lastBackOut = "no tracks to ride back on";
            Routes.LOG.info("[forgeward_routes] point-to-point: no ride back out ({}); asking again from here", lastBackOut);
            say("replan", replans, REPLANS);
            ask();
            return;
        }
        if (mc.player != null && lastLine != null) {
            var v = mc.player.getRootVehicle();
            double[] o = new double[2];
            lastLine.project(v.getX(), v.getY(), v.getZ(), 0, lastLine.length, o);
            double[] q = lastLine.at(Math.min(lastLine.length, o[0] + AVOID_AHEAD));
            avoid.add(new double[] {q[0], q[2], AVOID_R});
        }
        say("replan", replans, REPLANS);
        ask();
    }

    /** 1.4.12 free cuts: a cut of a saved route met a dead end. Carry on as a ride to the route's far end: ride back out along the cut's
     *  tracks and ask again from there, keeping out of the spot it was refused at, up to REPLANS times (the same as a blocked ride to a place). */
    static void cutBlocked(String name, double x, double y, double z, Runnable then) {
        resume = then;
        label = name; tx = x; ty = y; tz = z; home = false; replans = 0; avoid.clear(); backing = false; lastBackOut = ""; goPath.clear(); backCut = -1; lastBackTicks = -1;
        blocked();
    }

    /** The ride back out ended: arrived or blocked, ask again from where it is; anything else (the rider took over, a key) ends the go(). */
    static void backEnded(String why) {
        pending = false;
        if (!backing) return;
        backing = false;
        // 1.3.6: the go's path cut back to where the ride back out ended (the point nearest the horse, from where the back route ended on)
        Minecraft mc = Minecraft.getInstance();
        if (backCut >= 0 && backCut < goPath.size() && mc.player != null) {
            var v = mc.player.getRootVehicle(); int best = backCut; double bd = 1e18;
            for (int i = backCut; i < goPath.size(); i++) { double d = Math.hypot(goPath.get(i)[0] - v.getX(), goPath.get(i)[2] - v.getZ()); if (d < bd) { bd = d; best = i; } }
            goPath.subList(best + 1, goPath.size()).clear();
        }
        backCut = -1;
        if (!"arrived".equals(why) && !"blocked".equals(why)) { Routes.LOG.info("[forgeward_routes] point-to-point: the ride back out ended ({}); stopping", why); return; }
        Routes.LOG.info("[forgeward_routes] point-to-point: back out ({}); asking again", why);
        ask();
    }

    /** 1.4.14: what a cut's ride on to its next stop does when it arrives there (go on along the route), or null. */
    static Runnable resume;

    static void resumed() {
        pending = false;
        Runnable r = resume; resume = null;
        if (r != null) r.run();
    }

    static boolean riding() { return Replay.active() && (P2P_ID.equals(Replay.routeId()) || BACK_ID.equals(Replay.routeId())); }

    /**
     * 1.3.7: a hand-off queued by Replay.end (blocked() or backEnded()) and not yet run. Anything else asking "is point-to-point
     * still going?" in that tick was wrong the same way.
     */
    static boolean pending;
    public static boolean busy() { return waiting || backing || pending || riding(); }
}
