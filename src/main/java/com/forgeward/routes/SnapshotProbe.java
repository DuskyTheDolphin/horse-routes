package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.server.level.ServerLevel;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 1.3.0. A copy of the blocks round the horse, taken on the main thread in a millisecond or two (each section's
 * PalettedContainer.copy()), that the planner thread reads as a Footing.Probe: the same classification as ClientProbe
 * (ClientProbe.code), through this copy instead of the live level, which the main thread keeps changing. Outside the copied box
 * or in a chunk the client doesn't hold, a column reads UNLOADED, as an unloaded chunk always has. A chunk that isn't FULL yet
 * now reads UNLOADED like any other, and is counted (notReady), never waited for.
 */
public final class SnapshotProbe implements Footing.Probe, BlockGetter {
    private final Map<Long, PalettedContainer<BlockState>[]> chunks = new HashMap<>();
    private final int minSection, sectionCount, minBuild, height, x0, z0, x1, z1, yLo, yHi;
    private final BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
    public final double copyMs;
    private final long seq = Footing.seqNow();   // the block-change sequence the copy is as of (taken on the main thread)
    @Override public long seq() { return seq; }
    public final int sectionsCopied;
    /** Chunks in the box that weren't FULL right now (still generating, or not loaded): read as UNLOADED, never waited for. */
    public final int notReady;
    /** Never set in play. */
    public static volatile boolean testOldChunkWait = false;
    /** Server-side copies since start (the self-report reads these). Client copies aren't counted. */
    public static final AtomicLong SERVER_COPIES = new AtomicLong(), SERVER_NOT_READY = new AtomicLong();
    public static volatile double serverSlowestMs = 0;

    /** Copies every loaded chunk section that meets the box [x0..x1] x [yLo..yHi] x [z0..z1]. Main thread only. */
    @SuppressWarnings("unchecked")
    public SnapshotProbe(Level level, int x0, int yLo, int z0, int x1, int yHi, int z1) {
        long t0 = System.nanoTime();
        this.x0 = x0; this.z0 = z0; this.x1 = x1; this.z1 = z1;
        this.minBuild = level.getMinBuildHeight(); this.height = level.getHeight();
        this.yLo = Math.max(minBuild, yLo); this.yHi = Math.min(minBuild + height - 1, yHi);
        this.minSection = level.getMinSection(); this.sectionCount = level.getSectionsCount();
        int copied = 0, skipped = 0;
        int s0 = level.getSectionIndex(this.yLo), s1 = level.getSectionIndex(this.yHi);
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
            ChunkAccess c = testOldChunkWait
                    ? level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false)
                    : level.getChunkSource().getChunkNow(cx, cz);                         // FULL now or null: never waits, never loads
            if (c == null) { skipped++; continue; }
            LevelChunkSection[] secs = c.getSections();
            PalettedContainer<BlockState>[] copy = new PalettedContainer[sectionCount];
            for (int i = Math.max(0, s0); i <= Math.min(secs.length - 1, s1); i++) {
                if (secs[i] == null || secs[i].hasOnlyAir()) continue;
                copy[i] = secs[i].getStates().copy();
                copied++;
            }
            chunks.put(((long) cx << 32) ^ (cz & 0xffffffffL), copy);
        }
        sectionsCopied = copied; notReady = skipped;
        copyMs = (System.nanoTime() - t0) / 1e6;
        if (level instanceof ServerLevel) {
            SERVER_COPIES.incrementAndGet(); SERVER_NOT_READY.addAndGet(skipped);
            if (copyMs > serverSlowestMs) serverSlowestMs = copyMs;
        }
    }

    @Override public int at(int x, int y, int z) {
        if (x < x0 || x > x1 || z < z0 || z > z1 || y < yLo || y > yHi) {
            if (y < minBuild) return Footing.code(Footing.SOLID, 1);
            if (y >= minBuild + height) return Footing.code(Footing.AIR, 0);
            return Footing.code(Footing.UNLOADED, 0);
        }
        if (!chunks.containsKey(((long) (x >> 4) << 32) ^ ((z >> 4) & 0xffffffffL))) return Footing.code(Footing.UNLOADED, 0);
        m.set(x, y, z);
        return BlockCode.code(getBlockState(m), this, m);
    }

    // ---- BlockGetter over the copy, for collision shapes and fluid heights ----

    @Override public BlockState getBlockState(BlockPos p) {
        PalettedContainer<BlockState>[] c = chunks.get(((long) (p.getX() >> 4) << 32) ^ ((p.getZ() >> 4) & 0xffffffffL));
        if (c == null) return Blocks.AIR.defaultBlockState();
        int i = (p.getY() >> 4) - minSection;
        if (i < 0 || i >= c.length || c[i] == null) return Blocks.AIR.defaultBlockState();
        return c[i].get(p.getX() & 15, p.getY() & 15, p.getZ() & 15);
    }

    @Override public FluidState getFluidState(BlockPos p) { return getBlockState(p).getFluidState(); }
    @Override public BlockEntity getBlockEntity(BlockPos p) { return null; }
    @Override public int getHeight() { return height; }
    @Override public int getMinBuildHeight() { return minBuild; }
}
