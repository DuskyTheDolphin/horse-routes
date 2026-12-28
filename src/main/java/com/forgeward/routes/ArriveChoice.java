package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 1.4.9, the client half of a saved route's arrival option. Set on the route screen; read when a ride starts. - post (the
 * default, today's): a free hitching post near the end, else stay mounted (HitchArrive). - mounted: stop at the end, still
 * mounted, even with a free post near. - off: the rider steps off (the server does it, ArriveOff); the horse does what it does
 * after any dismount. - off_stay: the same, and the horse goes on Icy's Stay, so the whistle calls it. - back: the horse turns
 * and rides the route back to where it started, once. The ride back arrives as a plain ride: a post near the start if there is
 * one, else mounted. It never turns again. The route's own option wins over a post near its end. Home, ride-to-a-place and every
 * ride the mod starts itself keep the post.
 */
public final class ArriveChoice {
    private ArriveChoice() {}

    /** The next ride Replay starts is this mod's ride back: it arrives with the post, never turns again. Read once, by take. */
    private static boolean startingBack;

    /** Replay.start: this ride's arrival option. */
    static String take(String routeId) {
        boolean back = startingBack;
        startingBack = false;
        if (back || Replay.HOME_ID.equals(routeId) || RideTo.P2P_ID.equals(routeId) || RideTo.BACK_ID.equals(routeId) || HitchArrive.HITCH_ID.equals(routeId)) return Net.ARRIVE_POST;
        return of(routeId);
    }

    /** A saved route's option, as the server last sent its meta. */
    static String of(String routeId) {
        Edit.Meta m = ClientRoutes.metaOf(routeId);
        return m == null ? Net.ARRIVE_POST : m.arrival();
    }

    static String next(String now) {
        int i = Net.ARRIVALS.indexOf(now);
        return Net.ARRIVALS.get((i + 1) % Net.ARRIVALS.size());
    }

    public static String lastAct = "";

    /** Replay.end, queued (tell), on a ride that arrived with an option other than post or mounted. */
    static void arrived(String choice, String routeId, String name, boolean reverse) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || Replay.active()) { lastAct = "taken over"; return; }
        switch (choice) {
            case Net.ARRIVE_OFF, Net.ARRIVE_STAY -> {
                if (mc.getConnection() == null || !mc.getConnection().hasChannel(Net.Op.TYPE)) { lastAct = "no_server"; return; }
                PacketDistributor.sendToServer(new Net.Op("arrive_off", routeId, Net.ARRIVE_STAY.equals(choice) ? "stay" : ""));
                lastAct = choice;
            }
            case Net.ARRIVE_BACK -> {
                ClientRoutes.Item it = ClientRoutes.byId(routeId);
                if (it == null) { lastAct = "back refused"; return; }
                startingBack = true;
                boolean ok = Replay.start(mc, it.id, it.name, it.route, !reverse);
                startingBack = false;
                lastAct = ok ? "back" : "back refused";
                if (ok) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".arrive.back", name));
            }
            default -> { }
        }
        Routes.LOG.info("[forgeward_routes] arrival: \"{}\" arrived {}, set to {}: {}", name, reverse ? "at its start" : "at its end", choice, lastAct);
    }
}
