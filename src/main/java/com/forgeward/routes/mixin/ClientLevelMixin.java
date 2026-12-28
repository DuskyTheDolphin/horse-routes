package com.forgeward.routes.mixin;

import com.forgeward.routes.Footing;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1.2.5 C: every block the client sees change marks its column changed for the planner, so a column it cached before
 * (Footing.Maker) is read again at the next plan instead of after up to 200 ticks or a stuck spot. On the client thread.
 */
@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;I)V", at = @At("HEAD"))
    private void forgeward_routes$blockChanged(BlockPos pos, BlockState was, BlockState now, int flags, CallbackInfo ci) {
        if (was != now) Footing.columnChanged(pos.getX(), pos.getZ());
    }
}
