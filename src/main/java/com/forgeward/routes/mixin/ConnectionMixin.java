package com.forgeward.routes.mixin;

import com.forgeward.routes.Replay;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands each packet to the quiet hold (Replay.packet). A stalled server's tick sends nothing while the client carries on queueing vehicle
 * moves, and when it wakes it refuses every one over 10 blocks from where the tick began (handleMoveVehicle). On the netty thread.
 */
@Mixin(Connection.class)
abstract class ConnectionMixin {
    @Inject(method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"))
    private void forgeward_routes$packet(ChannelHandlerContext ctx, Packet<?> packet, CallbackInfo ci) {
        Replay.packet(packet);
    }
}
