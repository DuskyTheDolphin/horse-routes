package com.forgeward.routes.mixin;

import com.forgeward.routes.Replay;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While a route steers, the horse takes the route's heading, whatever the rider is looking at. tickRidden has just put the
 * rider's yaw on it (getRiddenRotation, which Icy also hooks), and travel reads the horse's yaw right after this, so writing
 * here beats both, with no priority to win. Client only: a ridden horse is moved by its rider's client, and the server takes the
 * yaw from the vehicle packet.
 */
@Mixin(AbstractHorse.class)
abstract class HorseSteerMixin implements com.forgeward.routes.PendingJump {
    /** Vanilla's pending riding jump (set by the release, fired in tickRidden when on the ground; javap 1.21.1: protected float). */
    @org.spongepowered.asm.mixin.Shadow protected float playerJumpPendingScale;

    /** 1.3.8 SP: Replay reads the pending release and drops a stale one. */
    @Override public float forgeward_routes$pending() { return playerJumpPendingScale; }
    @Override public void forgeward_routes$setPending(float scale) { playerJumpPendingScale = scale; }

    /**
     * 1.3.3 DH: before tickRidden fires a pending release, Replay checks Cover and room where the horse stands; a release that would fire as an
     * unplanned hop into cover is zeroed here. Client only, as the steer below: the rider's client moves its horse.
     */
    @Inject(method = "tickRidden(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/Vec3;)V", at = @At("HEAD"))
    private void forgeward_routes$holdPending(Player rider, Vec3 input, CallbackInfo ci) {
        if (playerJumpPendingScale > 0 && Replay.holdPending((AbstractHorse) (Object) this)) playerJumpPendingScale = 0;
    }

    @Inject(method = "tickRidden(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/Vec3;)V", at = @At("RETURN"))
    private void forgeward_routes$steer(Player rider, Vec3 input, CallbackInfo ci) {
        AbstractHorse self = (AbstractHorse) (Object) this;
        float heading = Replay.headingFor(self);
        if (Float.isNaN(heading)) return;
        self.setYRot(heading);
        self.yRotO = heading;
        self.setYBodyRot(heading);
        self.setYHeadRot(heading);
    }
}
