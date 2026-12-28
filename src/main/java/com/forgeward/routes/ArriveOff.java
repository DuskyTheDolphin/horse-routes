package com.forgeward.routes;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.fml.ModList;

/**
 * 1.4.9, the server half of "get off" and "get off, the horse stays": a saved route set to one of them arrived, and the rider's
 * client asks (Net.Op "arrive_off", arg "stay" or ""). The rider steps off. With "stay", a horse that is the rider's own goes on
 * Icy's Stay, the same command a hitching post sets, so Icy's whistle calls it. Plain "get off" leaves the horse to do what Icy
 * does after you step off.
 */
final class ArriveOff {
    private ArriveOff() {}

    static boolean stayWorks() { return ModList.get().isLoaded("icys_better_horses"); }

    /** Icy's owner is this player; only call when stayWorks. */
    static boolean owns(AbstractHorse h, ServerPlayer p) { return Icy.owner(h, p); }

    static void getOff(ServerPlayer p, boolean stay) {
        if (!(p.getVehicle() instanceof AbstractHorse h)) return;   // got off already, or never on a horse: nothing to do
        p.stopRiding();
        String why;
        if (!stay) why = "off";
        else if (!stayWorks()) why = "off_no_stay";
        else if (!Icy.owner(h, p)) why = "off_not_yours";
        else { Icy.stay(h); why = "stay"; }
        p.displayClientMessage(Component.translatable(Routes.MOD_ID + ".arrive." + why, h.getName()), true);
        Routes.LOG.info("[forgeward_routes] arrival: {} got off at {} {} {} ({})", p.getGameProfile().getName(), Math.round(h.getX()), Math.round(h.getY()), Math.round(h.getZ()), why);
    }

    private static final class Icy {
        static boolean owner(AbstractHorse h, ServerPlayer p) {
            return p.getUUID().equals(icy.betterhorses.net.IHorseData.of(h).bh_getOwner());
        }
        static void stay(AbstractHorse h) {
            icy.betterhorses.net.IHorseData.of(h).bh_setCommand(icy.betterhorses.net.registry.BhContent.COMMAND_STAY.getKey());
            h.getNavigation().stop();
        }
    }
}
