package com.forgeward.routes;

/**
 * 1.3.8 SP: vanilla's pending riding jump on a horse (AbstractHorse.playerJumpPendingScale, javap 1.21.1: protected float, set
 * by the release, fired and zeroed in tickRidden only on a tick the horse is on the ground). HorseSteerMixin implements it.
 */
public interface PendingJump {
    float forgeward_routes$pending();
    void forgeward_routes$setPending(float scale);

    static float of(net.minecraft.world.entity.animal.horse.AbstractHorse h) { return h instanceof PendingJump p ? p.forgeward_routes$pending() : 0; }
    static void clear(net.minecraft.world.entity.animal.horse.AbstractHorse h) { if (h instanceof PendingJump p) p.forgeward_routes$setPending(0); }
}
