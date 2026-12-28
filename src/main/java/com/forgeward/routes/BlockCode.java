package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Map;

/**
 * 1.3.0: one block's footing code from its state, read through any getter: the client's live level (ClientProbe), a copy on the client's
 * planner thread, or a copy of the server's loaded chunks (2F). Kept out of the client classes so a dedicated server can load it.
 */
public final class BlockCode {
    private BlockCode() {}

    // the name rule per block: HARM, BARRIER, LEAVES or -1. Concurrent: the planner threads read it too.
    private static final Map<Block, Integer> RULE = new java.util.concurrent.ConcurrentHashMap<>();
    /** 1.4.4: the rule for an invisible wall (Footing.invisibleWall): wood a full cell high, whatever its shape reads. */
    static final int SHELL = -2;

    /** This horse's own reach: its width, step, safe fall and full jump, from its attributes (both sides read the same ones; ClientProbe.horse). */
    public static Footing.Horse horse(net.minecraft.world.entity.animal.horse.AbstractHorse h) {
        Footing.Horse fh = new Footing.Horse();
        fh.half = h.getBbWidth() / 2;
        fh.step = h.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.STEP_HEIGHT);
        fh.safeDrop = Math.max(1, h.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.SAFE_FALL_DISTANCE) - 0.5);
        fh.body = h.getBbHeight() + Footing.RIDER;
        return fh.withJump(h.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.JUMP_STRENGTH) + h.getJumpBoostPower());
    }

    /** The rule cache, dropped. */
    public static void forget() { RULE.clear(); }

    public static int code(BlockState s, BlockGetter level, BlockPos m) {
        int rule = RULE.computeIfAbsent(s.getBlock(), b -> {
            if (!Footing.testOldShell && Footing.invisibleWall(BuiltInRegistries.BLOCK.getKey(b).toString())) return SHELL;
            // 1.3.3 LC: croptopia's leaf crops (LeafCropBlock, in minecraft:leaves and minecraft:crops) read as SOLID by their "_crop" name
            // and leaf collision: a floor in the canopy. Anything in minecraft:leaves is never a floor: a LeavesBlock is leaves
            // (Icy's leaf passthrough lets the horse through: LeafPassthroughMixin tests instanceof LeavesBlock); any other
            // block in the tag (leaf crops: they keep their collision) is a tree part, looked past for footing and in the way by
            // the room check.
            if (!Footing.testOldLeafName && b.defaultBlockState().is(net.minecraft.tags.BlockTags.LEAVES))
                return b instanceof net.minecraft.world.level.block.LeavesBlock ? Footing.LEAVES : Footing.TREE;
            String id = BuiltInRegistries.BLOCK.getKey(b).toString();
            int k = Footing.kind(Footing.classify(id, 1, 0, false));
            return k == Footing.SOLID ? -1 : k;
        });
        FluidState f = s.getFluidState();
        if (rule == Footing.HARM || f.is(FluidTags.LAVA)) return Footing.code(Footing.HARM, 0);
        if (rule == SHELL) return Footing.code(Footing.TREE, 1);   // wide (no NARROW): never looked past by the start-cell escapes
        VoxelShape sh = s.getCollisionShape(level, m);
        double top = sh.isEmpty() ? 0 : sh.max(Direction.Axis.Y);
        if (rule == Footing.BARRIER) return Footing.code(Footing.BARRIER, Math.max(1.5, top));
        // 1.3.1 Landing: a solid too narrow to stand on (its collision under 0.5 across either way: bamboo, lanterns, rods, pots) is a
        // barrier to go round, never a top to land on.
        if (top > 0.01 && rule == -1 && !Footing.testOldThinTop
                && (sh.max(Direction.Axis.X) - sh.min(Direction.Axis.X) < 0.5 || sh.max(Direction.Axis.Z) - sh.min(Direction.Axis.Z) < 0.5))
            return Footing.code(Footing.THIN, Math.max(1.5, top));   // 1.3.5: kept apart from fences and walls (Footing.THIN)
        if (rule == Footing.LEAVES) return Footing.code(Footing.LEAVES, top);
        // 1.3.5: a tree part under 0.5 across (a narrow Dynamic Trees branch) keeps its kind, flagged NARROW for the start-cell escape.
        boolean narrowTree = (rule == Footing.TREE || rule == Footing.LOG) && top > 0.01 && (sh.max(Direction.Axis.X) - sh.min(Direction.Axis.X) < 0.5 || sh.max(Direction.Axis.Z) - sh.min(Direction.Axis.Z) < 0.5);
        if (top > 0.01) return Footing.code(rule == Footing.TREE || rule == Footing.LOG || rule == Footing.FARM || rule == Footing.PATH ? rule : Footing.SOLID, top) | (f.is(FluidTags.WATER) ? Footing.WET : 0) | (narrowTree ? Footing.NARROW : 0);
        if (rule == Footing.CROP) return Footing.code(Footing.CROP, 0);
        if (f.is(FluidTags.WATER)) return Footing.code(Footing.WATER, f.getHeight(level, m));
        return Footing.code(Footing.AIR, 0);
    }
}
