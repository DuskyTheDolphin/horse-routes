package com.forgeward.routes;

import icy.betterhorses.net.IcysBetterHorsesClient;
import icy.betterhorses.net.client.HorseAutodriveController;
import icy.betterhorses.net.client.HorseGearController;
import net.minecraft.world.entity.animal.horse.AbstractHorse;

/**
 * Icy's Better Horses 2.1.4 gait, through its own client controller (javap): shift(horse, delta) clamps to 0..4 (halt, walk, trot,
 * canter, gallop), applies it and sends HorseGearPayload. Only Replay's RoutesClient.ICY paths load this class's Icy references.
 */
final class Gait {
    private Gait() {}

    static int current(AbstractHorse h) { return RoutesClient.ICY ? Link.current(h) : 0; }
    /** The selected gait without touching it: shift(h, 0) applies and sends a payload each call (javap 2.1.4), this reads the horse's data. */
    static int read(AbstractHorse h) { return RoutesClient.ICY ? Link.read(h) : 0; }
    static int set(AbstractHorse h, int from, int to) { return RoutesClient.ICY ? Link.shift(h, to - from) : to; }
    static void clearCruise() { if (RoutesClient.ICY) Link.clearCruise(); }
    static boolean freeLookHeld() { return Link.freeLook(); }
    /** Icy's charge meter (synced attachment CHARGE, javap 2.1.4): -1 not galloping or charge off; 100 = ready (gallop, toggle on, 20 straight ticks, no cooldown). */
    static int charge(AbstractHorse h) { return RoutesClient.ICY ? Link.charge(h) : -1; }

    private static final class Link {
        static int current(AbstractHorse h) { return HorseGearController.INSTANCE.shift(h, 0); }
        static int shift(AbstractHorse h, int delta) { return HorseGearController.INSTANCE.shift(h, delta); }
        static int read(AbstractHorse h) { return icy.betterhorses.net.IHorseData.of(h).bh_getGaitGear(); }
        static int charge(AbstractHorse h) { return icy.betterhorses.net.IHorseData.of(h).bh_getCharge(); }
        static void clearCruise() { HorseAutodriveController.INSTANCE.reset(); }
        static boolean freeLook() { return IcysBetterHorsesClient.FREE_LOOK_KEY.isDown(); }
    }
}
