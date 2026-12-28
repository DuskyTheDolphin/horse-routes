package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayDeque;
import java.util.Set;

/**
 * There it asks the server to tie it, which is the post's own mounted click (Hitch.use): the rider gets off, the horse goes on
 * Icy's Stay and the post's own "Tied ... to the post" line shows. - The horse can't get there (blocked, an animal in the way,
 * off the corridor, unloaded land), or the post was taken meanwhile: the next post in range, in turn (the server is asked which
 * it was). None left: it stops mounted and says why (hitch.none_reached), or the ride's own line when every post it tried had
 * been taken meanwhile. - The rider takes over (a key, getting off, hurt, another ride): it stops there, quietly.
 */
public final class HitchArrive {
    private HitchArrive() {}

    public static final String HITCH_ID = "hitch";
    /** Line points along the walk, about a block apart (the planner reads the line like a recorded route). */
    static final double STEP = 1.0;
    /** The walk to the post has arrived this close to its stand point, or to the nearest footing to it (Replay.atSpot). Until hitch-3a it was
     *  distance along the line, so a walk could end 2.8 to the side, then a short straight one pushed into the rail. */
    static final double END_SLACK = 0.5;
    /** A walk that can't get any closer but is this near its stand point asks for the tie from there. */
    static final double CLOSE = 1.5;
    /** An answer the server hasn't sent in this long ends the arrival there (the rider stays mounted). */
    static final int ANSWER_WAIT_TICKS = 100;
    /** Leg ends that mean "couldn't get there": try the next post. Any other end is the rider's own. */
    static final Set<String> CANT_REACH = Set.of("blocked", "in_the_way", "off_route", "no_land");

    /** The post's answers that mean "not a free post any more": no reason to say it couldn't be reached. */
    static final Set<String> TAKEN = Set.of("taken", "full", "no_post");

    public static String lastAnswer = "";
    public static int lastOffered, lastTried;
    public static String lastPost = "";

    static final double ASK_AHEAD = Routes.HITCH_ASK_AHEAD;

    /**
     * The arrived ride's own end line, held until the arrival is over: said if the ride stays mounted for want of a free post,
     * dropped if it ties, couldn't reach a free post, or stops.
     */
    private static Component heldLine;

    /** Replay.end: hold the ride's end line while the posts are asked for. False (say it now, as before) when the server has no posts to ask. */
    static boolean hold(Component line) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null || !mc.getConnection().hasChannel(Net.HitchAsk.TYPE)) { heldLine = null; return false; }
        heldLine = line;
        return true;
    }

    /** Stays mounted where the ride ended: the ride's own line, as it was before (W4). */
    private static void sayHeld() {
        if (heldLine != null) RoutesClient.say(heldLine);
        heldLine = null;
    }

    static boolean pending;
    private static boolean waiting, answered, arrivedHere, tying;
    private static int waitTicks, id, nextId = 1, askSeq = -1;
    private static final ArrayDeque<double[]> queue = new ArrayDeque<>();
    private static double[] cur;
    /** A free post in range has no room for the horse (HitchHook.NO_ROOM, alone or beside posts that have). */
    private static boolean noRoom;
    /** A free post couldn't be reached this arrival (one found taken doesn't count: it's no free post). */
    private static boolean unreached;

    /** An ask ahead was answered with at least one free post: the ride's end keeps its gait for the walk to it. */
    static boolean postsReady() { return answered && !queue.isEmpty() && askSeq == Replay.rideSeq(); }

    public static boolean busy() { return pending || waiting && arrivedHere || tying || Replay.active() && HITCH_ID.equals(Replay.routeId()); }

    /**
     * Replay's tick, once a ride, ASK_AHEAD before its end at (x, y, z): ask for the free posts there now, so the answer
     * is in by the time the horse arrives and it goes straight on to the post (the proof plan's "doesn't stop").
     */
    static void ahead(double x, double y, double z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null || !mc.getConnection().hasChannel(Net.HitchAsk.TYPE)) return;
        ask(x, y, z, false);
        askSeq = Replay.rideSeq();
    }

    private static void ask(double x, double y, double z, boolean atEnd) {
        queue.clear(); cur = null; noRoom = false; unreached = false; lastTried = 0; lastOffered = 0; lastPost = "";
        id = nextId++;
        waiting = true; answered = false; arrivedHere = atEnd; waitTicks = 0; lastAnswer = "asked";
        PacketDistributor.sendToServer(new Net.HitchAsk(id, x, y, z));
        Routes.LOG.info("[forgeward_routes] hitching: asking for free posts within {} of {} {} {}, {} (ask {})", Math.round(Routes.HITCH_RANGE), Math.round(x), Math.round(y), Math.round(z),
                atEnd ? "at the end" : "ahead of the end", id);
    }

    /** Replay.end, queued: a ride arrived with the horse at (x, y, z). seq = Replay.rideSeq() as that end left it. */
    static void arrived(double x, double y, double z, int seq) {
        pending = false;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        boolean asked = askSeq >= 0 && askSeq + 1 == seq && (waiting || answered);   // asked ahead on this same ride
        askSeq = -1;
        if (p == null || !(p.getControlledVehicle() instanceof AbstractHorse)) { lastAnswer = "off_horse"; waiting = false; queue.clear(); sayHeld(); return; }
        if (Replay.active() || RideTo.busy()) { lastAnswer = "taken over"; waiting = false; queue.clear(); heldLine = null; return; }
        if (asked) {
            arrivedHere = true;
            Routes.LOG.info("[forgeward_routes] hitching: the ride arrived at {} {} {}; {}", Math.round(x), Math.round(y), Math.round(z), answered ? "the posts were asked for ahead" : "waiting for the ask ahead");
            if (answered) go();
            return;
        }
        if (mc.getConnection() == null || !mc.getConnection().hasChannel(Net.HitchAsk.TYPE)) { lastAnswer = "no_server"; sayHeld(); return; }
        ask(x, y, z, true);
    }

    static void onSpots(Net.HitchSpots m) {
        if (!waiting || m.id() != id) return;
        waiting = false; answered = true;
        double[] s = m.spots();
        noRoom = false;
        lastOffered = 0;
        for (int i = 0; i + 5 < s.length; i += 6) {
            if (Double.isNaN(s[i])) { noRoom = true; continue; }
            double[] e = {s[i], s[i + 1], s[i + 2], s[i + 3], s[i + 4], s[i + 5]};
            if (queue.isEmpty() || !samePost(queue.peekLast(), e)) lastOffered++;
            queue.add(e);
        }
        Routes.LOG.info("[forgeward_routes] hitching: {} free post{} in range{} (ask {})", lastOffered, lastOffered == 1 ? "" : "s", noRoom ? " with room for the horse (another has none)" : "", id);
        if (arrivedHere) go();
    }

    /** The ride has arrived and the answer is in: the nearest post, or stay as the ride ended. */
    private static void go() {
        answered = false;
        if (Replay.active()) { lastAnswer = "taken over"; queue.clear(); heldLine = null; return; }
        if (queue.isEmpty() && !noRoom) { lastAnswer = "none"; sayHeld(); return; }
        next();
    }

    private static boolean samePost(double[] a, double[] b) { return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]; }

    public static double[] spot() { return cur == null ? null : new double[] {cur[3], cur[5]}; }

    /** The next post in turn. A tie rail's free rings come as one entry each: the one whose stand point is nearest the horse now. */
    private static double[] pick(AbstractHorse h) {
        double[] best = queue.poll();
        if (best == null) return null;
        while (!queue.isEmpty() && samePost(queue.peek(), best)) {
            double[] e = queue.poll();
            if (Math.hypot(e[3] - h.getX(), e[5] - h.getZ()) < Math.hypot(best[3] - h.getX(), best[5] - h.getZ())) best = e;
        }
        return best;
    }

    /** Walk to the next post in turn, or say none could be reached. */
    private static void next() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || !(p.getControlledVehicle() instanceof AbstractHorse h)) { lastAnswer = "off_horse"; queue.clear(); cur = null; if (lastTried > 0) heldLine = null; sayHeld(); return; }
        cur = pick(h);
        if (cur == null && !unreached && !noRoom) {   // every post tried was taken meanwhile: no free post, so the ride's own line
            lastAnswer = "none";
            Routes.LOG.info("[forgeward_routes] hitching: the {} post{} tried {} taken meanwhile; staying mounted", lastTried, lastTried == 1 ? "" : "s", lastTried == 1 ? "was" : "were");
            sayHeld();
            return;
        }
        if (cur == null) {
            heldLine = null;
            lastAnswer = "none_reached";
            Routes.LOG.info("[forgeward_routes] hitching: none of the {} post{} could be reached; staying mounted", lastTried, lastTried == 1 ? "" : "s");
            RoutesClient.say(Component.translatable(Routes.MOD_ID + ".hitch.none_reached"));
            return;
        }
        lastTried++;
        lastPost = (int) cur[0] + " " + (int) cur[1] + " " + (int) cur[2];
        Route line = line(h.getX(), h.getY(), h.getZ(), cur[3], cur[4], cur[5]);
        lastAnswer = "riding";
        Routes.LOG.info("[forgeward_routes] hitching: walking to the post at {} ({} of {}), stand point {} {} {}, {} blocks", lastPost, lastTried, lastOffered,
                String.format("%.1f", cur[3]), String.format("%.1f", cur[4]), String.format("%.1f", cur[5]), String.format("%.1f", line.length));
        if (!Replay.start(mc, HITCH_ID, Component.translatable(Routes.MOD_ID + ".hitch.leg").getString(), line, false)) {
            lastAnswer = "start refused"; queue.clear(); cur = null; heldLine = null;
        }
    }

    /** A straight line from the horse to the stand point, a point about every block; the planner goes round what's in the way. */
    static Route line(double x0, double y0, double z0, double x1, double y1, double z1) {
        double d = Math.hypot(x1 - x0, z1 - z0);
        int n = Math.max(2, (int) Math.ceil(d / STEP) + 1);
        double[] x = new double[n], y = new double[n], z = new double[n];
        byte[] f = new byte[n];
        for (int i = 0; i < n; i++) {
            double t = i / (double) (n - 1);
            x[i] = x0 + (x1 - x0) * t; y[i] = y0 + (y1 - y0) * t; z[i] = z0 + (z1 - z0) * t;
        }
        return new Route(x, y, z, f);
    }

    /** Replay.end, queued: the walk to the post ended. */
    static void legEnded(String why) {
        pending = false;
        if (cur == null) return;
        Minecraft mc = Minecraft.getInstance();
        double off = mc.player != null && mc.player.getControlledVehicle() instanceof AbstractHorse h ? Math.hypot(h.getX() - cur[3], h.getZ() - cur[5]) : 1e9;
        if ("arrived".equals(why) || CANT_REACH.contains(why)) {
            // A walk that can't get closer but is near asks for the tie from where it is. One further off ties nothing: it asks whether the
            // post is still a free one.
            boolean there = "arrived".equals(why) || off <= CLOSE;
            Routes.LOG.info("[forgeward_routes] hitching: the walk ended ({}) {} from the stand point{}", why, String.format("%.1f", off), there ? "" : "; couldn't reach it, asking whether the post is still free");
            tying = true; waitTicks = 0; lastAnswer = "tying";
            PacketDistributor.sendToServer(new Net.HitchTie(id, (int) cur[0], (int) cur[1], (int) cur[2], cur[3], cur[4], cur[5], there));
            return;
        }
        Routes.LOG.info("[forgeward_routes] hitching: the walk to the post ended ({}); stopping there", why);
        lastAnswer = "stopped: " + why; queue.clear(); cur = null; heldLine = null;
    }

    static void onTied(Net.HitchTied m) {
        if (!tying || m.id() != id) return;
        tying = false;
        Routes.LOG.info("[forgeward_routes] hitching: the post at {} answered {}", lastPost, m.result());
        if ("tied".equals(m.result())) { lastAnswer = "tied"; queue.clear(); cur = null; heldLine = null; return; }
        if ("not_riding".equals(m.result())) { lastAnswer = "stopped: " + m.result(); queue.clear(); cur = null; heldLine = null; return; }
        if (!TAKEN.contains(m.result())) { unreached = true; Routes.LOG.info("[forgeward_routes] hitching: couldn't reach the post at {}; trying the next", lastPost); }
        next();   // taken or full meanwhile, or the post went: the next one
    }

    /** Client tick: an answer that never came ends the arrival (the rider stays mounted). An ask ahead waits for the ride. */
    static void tick() {
        if (!(waiting && arrivedHere) && !tying) return;
        if (++waitTicks < ANSWER_WAIT_TICKS) return;
        Routes.LOG.info("[forgeward_routes] hitching: no answer from the server in {} s ({}); staying as it is", ANSWER_WAIT_TICKS / 20, waiting ? "ask" : "tie");
        if (waiting) sayHeld(); else heldLine = null;
        waiting = false; tying = false; queue.clear(); cur = null; lastAnswer = "no_answer";
    }
}
