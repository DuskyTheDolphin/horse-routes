package com.forgeward.routes;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

/**
 * Well-ridden ground wears into a real path: every ridden horse's hooves count, once per ride per block, and a block ridden over
 * on WEAR_RIDES separate rides becomes vanilla's dirt_path. Immersive Weathering 1.0.4 declares a tramples_paths tag (villager,
 * iron golem) that none of its classes reads, so the rule is ours: only a horse with a rider wears ground, so strays never do.
 * Writes into the live world, so: natural ground only (grass and dirt kinds), never another team's FTB claim, only the block a
 * ridden horse is standing on (so only generated, loaded land), and every write journalled with what was there for
 * /forgeward_routes wear undo. A worn block nobody rides for heal_days heals back, a few at a time. Counts that never reached a
 * path fade the same way, so a line that still wandered leaves nothing. Server side only; nothing is sent to clients (the
 * planner reads dirt_path off the blocks).
 */
public final class Wear extends SavedData {
    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();
    public static final ModConfigSpec.BooleanValue ENABLED = B.comment("Ridden horses wear well-used ground into dirt paths (natural ground only, never in another team's claim)")
            .translation("forgeward_routes.config.wear_paths").define("wear_paths", true);
    public static final ModConfigSpec.IntValue RIDES = B.comment("Separate rides over a block before it wears to a path")
            .translation("forgeward_routes.config.wear_rides").defineInRange("wear_rides", 5, 2, 100);
    public static final ModConfigSpec.IntValue HEAL_DAYS = B.comment("In-game days nobody rides a worn block before it heals back, a few at a time")
            .translation("forgeward_routes.config.heal_days").defineInRange("heal_days", 7, 1, 365);
    public static final ModConfigSpec SPEC = B.build();

    public static final boolean TEST = false;
    public static boolean testOff;
    public static boolean testOldSnow;
    public static long testHealTicks = -1;
    public static int testScanEvery = -1, testHealPerScan = -1;
    public static BiPredicate<ServerLevel, BlockPos> testClaimedByOther;

    private static final int SCAN_EVERY = 600, HEAL_PER_SCAN = 4;
    private static final Set<String> NATURAL_IDS = Set.of("immersive_weathering:rooted_grass_block");
    /**
     * The Roads More Travelled's trampled ground. TRMT wears grass and dirt into these under feet and hooves and regrows them in
     * their own random tick; 5 rides here turn its trail into a lasting dirt path, and the journal keeps the eroded state
     * (stage, facing) for undo. TRMT never writes over a path: its regrowth runs only in its own blocks, and its start-up
     * migration and convert command test the block first.
     */
    static final Set<String> TRMT_IDS = Set.of("trmt:eroded_grass_block", "trmt:eroded_dirt", "trmt:eroded_coarse_dirt");
    /** Test only: TRMT's eroded ground is refused as before. */
    public static boolean testOldTrmt;

    static final class Count { int n, lastRide; long lastTick; }
    static final class Worn { BlockState was, wasAbove; long placed, ridden; }

    final Map<Long, Count> counts = new HashMap<>();
    final Map<Long, Worn> worn = new LinkedHashMap<>();
    int nextRide;

    /**
     * 1.3.0 2D, the wear hold: when a route learns, the blocks along the stretch that changed are held for HOLD_RIDES separate
     * rides over them (anyone's), then count as before. A line still settling never wears a path it may leave again.
     */
    public static final int HOLD_RIDES = 3;
    public static boolean testOldHold;
    final Map<Long, int[]> held = new HashMap<>();
    private static int heldNow, heldRidesNow, staleNow;
    public static boolean testOldStale;
    public void resetForTest() { counts.clear(); worn.clear(); held.clear(); setDirty(); }

    public static final double CHANGED = 0.5;
    public static final int BAND = 2;
    public static boolean testOldHoldBand;
    private static int reheldNow;
    public static int hold(net.minecraft.server.MinecraftServer s, String dim, Route old, Route now) {
        if (old == null || now == null || (TEST && testOldHold)) return 0;
        ServerLevel sl = null;
        for (ServerLevel l : s.getAllLevels()) if (l.dimension().location().toString().equals(dim)) sl = l;
        if (sl == null) return 0;
        Wear w = get(sl);
        int n = 0;
        double[] o = new double[2];
        for (double a = 0; a <= now.length; a += 0.5) {
            double[] p = now.at(a);
            old.project(p[0], p[1], p[2], 0, old.length, o);
            double[] q = old.at(o[0]);
            boolean oldBand = TEST && testOldHoldBand;
            if (Math.hypot(p[0] - q[0], p[2] - q[2]) <= (oldBand ? 1.5 : CHANGED)) continue;
            int y = Mth.floor(p[1] - 0.2), band = oldBand ? 1 : BAND;
            for (int x = Mth.floor(p[0]) - band; x <= Mth.floor(p[0]) + band; x++) for (int z = Mth.floor(p[2]) - band; z <= Mth.floor(p[2]) + band; z++) for (int dy = -1; dy <= 0; dy++) {
                long k = BlockPos.asLong(x, y + dy, z);
                if (w.held.put(k, new int[] {HOLD_RIDES, -1}) == null) n++; else reheldNow++;
            }
        }
        if (n > 0) { w.setDirty(); heldNow += n; }
        return n;
    }

    // This run only: who is riding which ride, and what happened since the last report line.
    private static final Map<UUID, int[]> riding = new HashMap<>();
    private static int ridesStarted, wornNow, healedNow, refusedGround, refusedClaim, refusedTop;
    private static boolean announced;

    public static Wear get(ServerLevel l) {
        return l.getDataStorage().computeIfAbsent(new SavedData.Factory<>(Wear::new, Wear::load), "forgeward_routes_wear");
    }

    // ---- the tick ----

    static void tick(LevelTickEvent.Post e) {
        if (!(e.getLevel() instanceof ServerLevel sl) || !ENABLED.get()) return;
        long now = sl.getGameTime();
        if (!announced) {
            announced = true;
            long trmt = TRMT_IDS.stream().filter(id -> BuiltInRegistries.BLOCK.containsKey(net.minecraft.resources.ResourceLocation.parse(id))).count();
            Routes.LOG.info("[forgeward_routes] worn paths on: {} rides wear a block, through snow, on TRMT's trampled ground {}/{}, heal after {} days unridden, claims checked {}{}", RIDES.get(),
                    trmt, TRMT_IDS.size(), HEAL_DAYS.get(),
                    ModList.get().isLoaded("ftbchunks") ? "with FTB Chunks" : "nowhere (FTB Chunks not loaded)", TEST ? ", test hooks on" : "");
        }
        if ((now & 1) != 0) return;
        Wear w = null;
        for (ServerPlayer p : sl.players()) {
            Entity v = p.getVehicle();
            if (!(v instanceof AbstractHorse h) || h.getControllingPassenger() != p || !h.isSaddled()) { riding.remove(p.getUUID()); continue; }
            if (w == null) w = get(sl);
            int dim = sl.dimension().location().hashCode();
            int[] r = riding.get(p.getUUID());
            // A ride is one horse, mounted: a new horse (or the same one mounted again) is a new ride.
            if (r == null || r[1] != dim || r[2] != h.getId()) { r = new int[] {++w.nextRide, dim, h.getId()}; riding.put(p.getUUID(), r); ridesStarted++; w.setDirty(); }
            if (!h.onGround() || h.isInWater()) continue;
            // The block under the hooves, across the footprint shrunk to about a block: a strip 1 to 2 wide.
            double hw = Math.max(0.3, h.getBbWidth() / 2 - 0.2);
            int y = Mth.floor(h.getY() - 0.2);
            for (int x = Mth.floor(h.getX() - hw); x <= Mth.floor(h.getX() + hw); x++)
                for (int z = Mth.floor(h.getZ() - hw); z <= Mth.floor(h.getZ() + hw); z++) w.touch(sl, through(sl, new BlockPos(x, y, z)), r[0], p, now);
        }
        if (now % (TEST && testScanEvery > 0 ? testScanEvery : SCAN_EVERY) == 0) {
            if (w == null) w = get(sl);
            w.scan(sl, now);
        }
    }

    private void touch(ServerLevel sl, BlockPos pos, int ride, ServerPlayer p, long now) {
        long k = pos.asLong();
        Worn wn = worn.get(k);
        if (wn != null) {
            // 1.3.0: a journalled block that is no longer a path (built over, replaced) was treated as worn for good, and riding it kept its
            // entry fresh so it never healed either.
            if ((TEST && testOldStale) || sl.getBlockState(pos).is(Blocks.DIRT_PATH)) { if (now - wn.ridden > 200) { wn.ridden = now; setDirty(); } return; }
            worn.remove(k);
            staleNow++;
            setDirty();
        }
        int[] hd = held.get(k);
        if (hd != null) {
            // 1.3.0 2D: a held block (a stretch a route just learned) doesn't count this ride; each separate ride uses up one of its holds.
            if (hd[1] != ride) { hd[1] = ride; hd[0]--; heldRidesNow++; setDirty(); }
            if (hd[0] <= 0) held.remove(k);
            return;
        }
        Count c = counts.computeIfAbsent(k, q -> new Count());
        c.lastTick = now;
        if (c.lastRide == ride) return;
        c.lastRide = ride; c.n++;
        setDirty();
        if (c.n >= RIDES.get() && !(TEST && testOff)) wear(sl, pos, k, c, p, now);
    }

    private void wear(ServerLevel sl, BlockPos pos, long k, Count c, ServerPlayer p, long now) {
        BlockState s = sl.getBlockState(pos), above = sl.getBlockState(pos.above());
        String why = !natural(s) ? "ground" : !roomAbove(above) ? "top" : claimedByOther(sl, pos, p) ? "claim" : null;
        if (why != null) {
            // Not wearable now: it needs as many rides again before it's looked at, so a refused block isn't checked on every hoof.
            c.n = 0;
            switch (why) { case "ground" -> refusedGround++; case "top" -> refusedTop++; default -> refusedClaim++; }
            return;
        }
        Worn wn = new Worn();
        wn.was = s; wn.wasAbove = above; wn.placed = now; wn.ridden = now;
        if (!above.isAir()) sl.setBlock(pos.above(), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        sl.setBlock(pos, Blocks.DIRT_PATH.defaultBlockState(), Block.UPDATE_ALL);
        worn.put(k, wn);
        counts.remove(k);
        wornNow++;
        setDirty();
        if (TEST) Routes.LOG.info("[forgeward_routes] wear: {} wore to a path after {} rides", BuiltInRegistries.BLOCK.getKey(s.getBlock()), c.n);
    }

    /**
     * Paths wear through snow: riding packs the snow and wears the ground under it, so a busy route stays visible all year. A
     * horse on deep snow stands on the layer itself: the ground is the block under it. When that ground wears, the layer over it
     * goes (packed into the path), and the journal keeps it for undo; snow doesn't settle on a path afterwards (a path's top
     * isn't a full face), so the path stays in sight.
     */
    static BlockPos through(ServerLevel sl, BlockPos p) {
        if (TEST && testOldSnow) return p;
        return sl.getBlockState(p).is(Blocks.SNOW) ? p.below() : p;
    }
    static boolean natural(BlockState s) {
        return s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.DIRT) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM) || s.is(Blocks.ROOTED_DIRT)
                || NATURAL_IDS.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString())
                || !(TEST && testOldTrmt) && TRMT_IDS.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString());
    }

    /** Air, a small plant or a snow layer, which go when the ground becomes a path (journalled with it). Never a crop, a two-block plant, a fluid or a block entity. */
    static boolean roomAbove(BlockState a) {
        if (a.isAir()) return true;
        return a.canBeReplaced() && a.getFluidState().isEmpty() && !a.hasBlockEntity() && !(a.getBlock() instanceof CropBlock)
                && !(a.getBlock() instanceof DoublePlantBlock) && (!a.is(Blocks.SNOW) || !(TEST && testOldSnow));
    }

    private static boolean claimedByOther(ServerLevel sl, BlockPos pos, ServerPlayer p) {
        if (TEST && testClaimedByOther != null) return testClaimedByOther.test(sl, pos);
        return ModList.get().isLoaded("ftbchunks") && Ftb.otherTeam(sl, pos, p.getUUID());
    }

    /** Only touched when FTB Chunks is loaded, so its classes never load without it. */
    private static final class Ftb {
        static boolean otherTeam(ServerLevel sl, BlockPos pos, UUID rider) {
            try {
                Object api = Class.forName("dev.ftb.mods.ftbchunks.api.FTBChunksAPI").getMethod("api").invoke(null);
                if (!(boolean) call(api, "dev.ftb.mods.ftbchunks.api.FTBChunksAPI$API", "isManagerLoaded")) return true;   // can't tell yet: leave it
                Object manager = call(api, "dev.ftb.mods.ftbchunks.api.FTBChunksAPI$API", "getManager");
                Class<?> dimPos = Class.forName("dev.ftb.mods.ftblibrary.math.ChunkDimPos");
                Object at = dimPos.getConstructor(net.minecraft.world.level.Level.class, BlockPos.class).newInstance(sl, pos);
                Object c = Class.forName("dev.ftb.mods.ftbchunks.api.ClaimedChunkManager").getMethod("getChunk", dimPos).invoke(manager, at);
                if (c == null) return false;
                Object data = call(c, "dev.ftb.mods.ftbchunks.api.ClaimedChunk", "getTeamData");
                Object team = call(data, "dev.ftb.mods.ftbchunks.api.ChunkTeamData", "getTeam");
                return team == null || !((Set<?>) call(team, "dev.ftb.mods.ftbteams.api.Team", "getMembers")).contains(rider);
            } catch (ReflectiveOperationException e) {
                if (!failed) { failed = true; Routes.LOG.warn("[forgeward_routes] wear: FTB Chunks' claims can't be read, so no ground wears", e); }
                return true;
            }
        }

        private static boolean failed;

        /** Through the public interface, since the class behind it may not be public. */
        private static Object call(Object on, String type, String method) throws ReflectiveOperationException {
            return Class.forName(type).getMethod(method).invoke(on);
        }
    }

    // ---- healing and the report line ----

    private void scan(ServerLevel sl, long now) {
        long heal = TEST && testHealTicks > 0 ? testHealTicks : HEAL_DAYS.get() * 24000L;
        int healed = 0;
        for (Iterator<Map.Entry<Long, Worn>> it = worn.entrySet().iterator(); it.hasNext() && healed < (TEST && testHealPerScan > 0 ? testHealPerScan : HEAL_PER_SCAN); ) {
            Map.Entry<Long, Worn> e = it.next();
            if (now - e.getValue().ridden <= heal) continue;
            BlockPos pos = BlockPos.of(e.getKey());
            if (!sl.isLoaded(pos)) continue;   // heals only where the land is loaded: never loads a chunk to do it
            if (sl.getBlockState(pos).is(Blocks.DIRT_PATH)) { sl.setBlock(pos, e.getValue().was, Block.UPDATE_ALL); healed++; }
            it.remove();
            setDirty();
        }
        healedNow += healed;
        int faded = 0;
        for (Iterator<Count> it = counts.values().iterator(); it.hasNext(); ) if (now - it.next().lastTick > heal) { it.remove(); faded++; }
        if (faded > 0) setDirty();
        if (wornNow + healedNow + faded + refusedGround + refusedTop + refusedClaim + heldNow + reheldNow + heldRidesNow + staleNow > 0 || ridesStarted > 0) {
            Routes.LOG.info("[forgeward_routes] wear, {}: rides started {}, worn {}, healed {}, counts faded {}, refused (ground {}, something on top {}, claim {}); held for a learned stretch {} new, {} re-held, {} rides held off; journal entries no longer a path dropped {}; on this level {} worn, {} counting, {} held{}",
                    sl.dimension().location(), ridesStarted, wornNow, healedNow, faded, refusedGround, refusedTop, refusedClaim, heldNow, reheldNow, heldRidesNow, staleNow, worn.size(), counts.size(), held.size(),
                    TEST && testOldHold ? " (old rule: no hold)" : "");
            ridesStarted = wornNow = healedNow = refusedGround = refusedTop = refusedClaim = heldNow = reheldNow = heldRidesNow = staleNow = 0;
        }
    }

    public int wornCount() { return worn.size(); }
    public int countingCount() { return counts.size(); }
    public int heldCount() { return held.size(); }
    public Map<Long, BlockState> journalWas() { Map<Long, BlockState> m = new HashMap<>(); worn.forEach((k, v) -> m.put(k, v.was)); return m; }

    /** Puts back every journalled block that is still a path, and what stood on it if that spot is still empty. {restored, changed since}. */
    public int[] undoAll(ServerLevel sl) {
        int back = 0, changed = 0;
        for (Map.Entry<Long, Worn> e : worn.entrySet()) {
            BlockPos pos = BlockPos.of(e.getKey());
            if (!sl.getBlockState(pos).is(Blocks.DIRT_PATH)) { changed++; continue; }
            sl.setBlock(pos, e.getValue().was, Block.UPDATE_ALL);
            if (!e.getValue().wasAbove.isAir() && sl.getBlockState(pos.above()).isAir()) sl.setBlock(pos.above(), e.getValue().wasAbove, Block.UPDATE_ALL);
            back++;
        }
        worn.clear();
        counts.clear();
        held.clear();
        setDirty();
        return new int[] {back, changed};
    }

    static void commands(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("forgeward_routes")
                .then(Commands.literal("undo").then(Commands.argument("id", com.mojang.brigadier.arguments.StringArgumentType.word())
                        .executes(c -> Routes.undo(c.getSource().getPlayerOrException(), com.mojang.brigadier.arguments.StringArgumentType.getString(c, "id")))))
                .then(Commands.literal("wear").requires(s -> s.hasPermission(2))
                        .then(Commands.literal("status").executes(c -> {
                            Wear w = get(c.getSource().getLevel());
                            int n = 0; for (Count k : w.counts.values()) n = Math.max(n, k.n);
                            String line = "wear status: " + w.worn.size() + " worn, " + w.counts.size() + " counting (most rides on one block " + n + "), " + w.held.size() + " held, rides so far " + w.nextRide + ", on " + ENABLED.get();
                            c.getSource().sendSuccess(() -> Component.literal(line), false);
                            Routes.LOG.info("[forgeward_routes] {}", line);
                            return 1;
                        }))
                        .then(Commands.literal("undo").executes(c -> {
                            int[] r = get(c.getSource().getLevel()).undoAll(c.getSource().getLevel());
                            String line = "wear undo: " + r[0] + " blocks put back, " + r[1] + " changed since and left alone";
                            c.getSource().sendSuccess(() -> Component.literal(line), true);
                            Routes.LOG.info("[forgeward_routes] {}", line);
                            return 1;
                        }))));
    }

    // ---- saved with the level ----

    private static Wear load(CompoundTag t, HolderLookup.Provider r) {
        Wear w = new Wear();
        w.nextRide = t.getInt("next_ride");
        long[] c = t.getLongArray("counts");
        for (int i = 0; i + 2 < c.length; i += 3) {
            Count k = new Count();
            k.n = (int) (c[i + 1] >> 32); k.lastRide = (int) c[i + 1]; k.lastTick = c[i + 2];
            w.counts.put(c[i], k);
        }
        var blocks = r.lookupOrThrow(Registries.BLOCK);
        ListTag l = t.getList("worn", Tag.TAG_COMPOUND);
        for (int i = 0; i < l.size(); i++) {
            CompoundTag e = l.getCompound(i);
            Worn wn = new Worn();
            wn.was = NbtUtils.readBlockState(blocks, e.getCompound("was"));
            wn.wasAbove = NbtUtils.readBlockState(blocks, e.getCompound("above"));
            wn.placed = e.getLong("placed"); wn.ridden = e.getLong("ridden");
            w.worn.put(e.getLong("p"), wn);
        }
        long[] hl = t.getLongArray("held");
        for (int i = 0; i + 1 < hl.length; i += 2) w.held.put(hl[i], new int[] {(int) (hl[i + 1] >> 32), (int) hl[i + 1]});
        return w;
    }

    @Override public CompoundTag save(CompoundTag t, HolderLookup.Provider r) {
        t.putInt("next_ride", nextRide);
        long[] c = new long[counts.size() * 3];
        int i = 0;
        for (Map.Entry<Long, Count> e : counts.entrySet()) {
            c[i++] = e.getKey(); c[i++] = ((long) e.getValue().n << 32) | (e.getValue().lastRide & 0xffffffffL); c[i++] = e.getValue().lastTick;
        }
        t.putLongArray("counts", c);
        ListTag l = new ListTag();
        for (Map.Entry<Long, Worn> e : worn.entrySet()) {
            CompoundTag x = new CompoundTag();
            x.putLong("p", e.getKey());
            x.put("was", NbtUtils.writeBlockState(e.getValue().was));
            x.put("above", NbtUtils.writeBlockState(e.getValue().wasAbove));
            x.putLong("placed", e.getValue().placed); x.putLong("ridden", e.getValue().ridden);
            l.add(x);
        }
        t.put("worn", l);
        long[] hl = new long[held.size() * 2];
        int j = 0;
        for (Map.Entry<Long, int[]> e : held.entrySet()) { hl[j++] = e.getKey(); hl[j++] = ((long) e.getValue()[0] << 32) | (e.getValue()[1] & 0xffffffffL); }
        t.putLongArray("held", hl);
        return t;
    }
}
