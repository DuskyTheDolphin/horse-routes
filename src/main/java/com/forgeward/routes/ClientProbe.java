package com.forgeward.routes;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The client's blocks for Footing: the real collision shape and fluid of each block, and the shared name rules for what hurts, what to
 * go round and what's leaves. Only what the client already holds: an unloaded chunk answers UNLOADED, it never asks for one
 * (ClientLevel.hasChunk always answers true, so the chunk cache is asked; memory client-level-haschunk-lies).
 */
public final class ClientProbe implements Footing.Probe {
    private final ClientLevel level;
    private final BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
    public int reads;

    public ClientProbe(ClientLevel level) { this.level = level; }

    @Override public int at(int x, int y, int z) {
        reads++;
        if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) return Footing.code(Footing.UNLOADED, 0);
        if (y < level.getMinBuildHeight()) return Footing.code(Footing.SOLID, 1);
        if (y >= level.getMaxBuildHeight()) return Footing.code(Footing.AIR, 0);
        m.set(x, y, z);
        return code(level.getBlockState(m), level, m);
    }

    /** One block's footing code (BlockCode, shared with the planner threads and the server). */
    static int code(BlockState s, net.minecraft.world.level.BlockGetter level, BlockPos m) { return BlockCode.code(s, level, m); }

    /** Ready-line self-check: a 17 x 17 x 17 box round a spot, every cell's code through a copy against the live level. "ok (N cells)" or the first misread. */
    public static String copyCheck(ClientLevel level, BlockPos at) {
        if (level == null || at == null) return "no level";
        SnapshotProbe sp = new SnapshotProbe(level, at.getX() - 8, at.getY() - 8, at.getZ() - 8, at.getX() + 8, at.getY() + 8, at.getZ() + 8);
        ClientProbe live = new ClientProbe(level);
        int n = 0;
        for (int x = at.getX() - 8; x <= at.getX() + 8; x++) for (int y = at.getY() - 8; y <= at.getY() + 8; y++) for (int z = at.getZ() - 8; z <= at.getZ() + 8; z++) {
            int a = live.at(x, y, z), b = sp.at(x, y, z);
            if (a != b) return "MISREAD " + Footing.kind(a) + "/" + Footing.kind(b) + " at " + (y - at.getY()) + " up after " + n + " cells";
            n++;
        }
        return "ok (" + n + " cells, " + sp.sectionsCopied + " sections copied in " + String.format("%.2f", sp.copyMs) + " ms)";
    }

    /** The block's name, for saying what's in the way. Never its position. */
    public Component name(int x, int y, int z) {
        m.set(x, y, z);
        return level.getBlockState(m).getBlock().getName();
    }

    public String id(int x, int y, int z) {
        m.set(x, y, z);
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(m).getBlock()).toString();
    }

    /** This horse's own reach: its width, step, safe fall and full jump, from the attributes the server syncs to its rider. */
    public static Footing.Horse horse(AbstractHorse h) { return BlockCode.horse(h); }
}
