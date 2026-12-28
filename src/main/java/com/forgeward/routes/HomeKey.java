package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;

/** The Home key: no route to choose, it finds the shortest ride home from here over your routes and goes. Pressed again on the way, it stops. */
public final class HomeKey {
    private HomeKey() {}

    public static String lastAnswer = "";

    private static void say(String key, Object... args) {
        lastAnswer = key;
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".home." + key, args));
    }

    static void pressed(Minecraft mc) {
        if (Replay.goingHome()) { Replay.end("user", false); return; }
        LocalPlayer p = mc.player;
        Net.HomeAt h = ClientRoutes.home();
        if (h == null) {
            // 1.3.0 2E: no Home of my own: the server's (my respawn point, else the world spawn), over open land.
            if (RideTo.homeOverLand(mc, null)) { lastAnswer = "p2p"; return; }
            say("none", RoutesClient.LIST.getTranslatedKeyMessage());
            return;
        }
        String dim = p.level().dimension().location().toString();
        if (!dim.equals(h.dim())) { say("other_dim"); return; }
        if (!(p.getControlledVehicle() instanceof AbstractHorse)) {
            lastAnswer = "ride_first";
            RoutesClient.say(Component.translatable(Routes.MOD_ID + ".list.ride_first"));
            return;
        }
        Entity at = p.getRootVehicle();
        var src = ClientRoutes.sources(dim);
        HomePlan plan = HomePlan.plan(src, ClientRoutes.joins(), h.x(), h.y(), h.z(), at.getX(), at.getY(), at.getZ(), Replay.NEAR);
        switch (plan.kind) {
            case AT_HOME -> say("here");
            // 1.3.0 2E: no route reaches: ride home over open land (point-to-point).
            case OUT_OF_RANGE -> { if (RideTo.homeOverLand(mc, h)) lastAnswer = "p2p"; else say("out_of_range", Math.round(plan.nearest)); }
            case NOT_CONNECTED -> { if (RideTo.homeOverLand(mc, h)) lastAnswer = "p2p"; else say("not_connected"); }
            case OK -> {
                lastAnswer = "go";
                Routes.LOG.info("[forgeward_routes] home: {} legs, {} blocks", plan.legs.size(), Math.round(plan.line.length));
                Replay.startHome(mc, plan);
            }
        }
    }
}
