package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.animal.horse.AbstractHorse;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The ridden horse's short plan, published for other client mods. Client side only, read only, no game state changed by reading
 * it. Whoever drives the horse (auto-ride or a route being followed) publishes each new plan here, and null points when it
 * stops. Positions are world block coordinates on this client; nothing here is sent anywhere. API version 1. Use: {@code
 * HorsePlan.current()} any tick, or {@code HorsePlan.listen(s -> ...)} for each new plan (client thread).
 */
public final class HorsePlan {
    private HorsePlan() {}

    public static final int API_VERSION = 2;
    /**
     * API 2: stop points along a plan, where the driver means to pause (reason, ticks to wait). Read with stops(); the Snapshot
     * record is unchanged from API 1.
     */
    public record Stop(double x, double y, double z, String reason, int waitTicks) {}
    private static volatile java.util.List<Stop> stops = java.util.List.of();
    public static java.util.List<Stop> stops() { return stops; }
    static void publishStops(java.util.List<Stop> s) { stops = s == null ? java.util.List.of() : java.util.List.copyOf(s); }
    /** Point kinds: how the horse gets to this point from the one before. */
    public static final byte WALK = 0, JUMP = 1, HOP = 2, SWIM = 3;

    /**
     * One plan. driver: "auto" (auto-ride) or "route" (a route or the Home key). horseId: the ridden horse's entity id. gameTime: the
     * client level's game time when it was made. x/y/z: the path from the horse forward, about 20 blocks (y = the footing under it).
     * kind: per point, WALK/JUMP/HOP/SWIM. state: "cruise", "holding", "stopping", "slowing", a gait name, or "off" (then no points).
     */
    public record Snapshot(String driver, int horseId, long gameTime, double[] x, double[] y, double[] z, byte[] kind, String state) {
        public int size() { return x.length; }
        /** The drive stopped. A drive that's on but has no way planned this moment (holding) has no points but isn't off. */
        public boolean off() { return "off".equals(state); }
    }

    private static volatile Snapshot current;
    private static final List<Consumer<Snapshot>> listeners = new CopyOnWriteArrayList<>();
    static long published;

    /** The latest plan, or null if nothing has driven a horse yet this session. A stopped drive leaves an "off" snapshot with no points. */
    public static Snapshot current() { return current; }

    /** Called on the client thread with each new snapshot. A listener that throws is logged and dropped. */
    public static void listen(Consumer<Snapshot> l) { listeners.add(l); }

    public static void unlisten(Consumer<Snapshot> l) { listeners.remove(l); }

    public static int listenerCount() { return listeners.size(); }
    public static long published() { return published; }

    static void publish(String driver, AbstractHorse horse, Footing.Plan plan, String state) {
        int n = plan == null ? 0 : plan.pts.size();
        double[] x = new double[n], y = new double[n], z = new double[n];
        byte[] k = new byte[n];
        for (int i = 0; i < n; i++) {
            Footing.Point p = plan.pts.get(i);
            x[i] = p.x; y[i] = p.floor; z[i] = p.z;
            k[i] = p.water ? SWIM : p.edge == Footing.E_JUMP ? JUMP : p.edge == Footing.E_HOP ? HOP : WALK;
        }
        Minecraft mc = Minecraft.getInstance();
        Snapshot s = new Snapshot(driver, horse == null ? -1 : horse.getId(), mc.level == null ? 0 : mc.level.getGameTime(), x, y, z, k, state);
        current = s;
        published++;
        for (Consumer<Snapshot> l : listeners) {
            try { l.accept(s); }
            catch (Throwable t) { listeners.remove(l); Routes.LOG.error("[forgeward_routes] a HorsePlan listener threw and was dropped", t); }
        }
    }
}
