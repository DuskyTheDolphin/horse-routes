package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** RoadWeaver, MCA and Millenaire are read by reflection, so routes needs none of them; a missing one simply adds nothing. */
public final class Road {
    public static final int NONE = 0, PATH = 1, TRMT = 2, WORN = 3, RW = 4, TOWN = 5;
    public static final String[] NAMES = {"none", "path", "trmt", "worn", "roadweaver", "town street"};

    static final Set<String> STREET = Set.of("minecraft:cobblestone", "minecraft:mossy_cobblestone", "minecraft:stone", "minecraft:stone_bricks",
            "minecraft:mossy_stone_bricks", "minecraft:cracked_stone_bricks", "minecraft:gravel", "minecraft:cobblestone_slab", "minecraft:stone_slab",
            "minecraft:stone_brick_slab", "minecraft:smooth_stone", "minecraft:andesite", "minecraft:polished_andesite");

    private final ServerLevel level;
    private final Set<Long> worn;
    /** RoadWeaver's segment middles {x, z, half width}, filed under every 16-block cell their circle touches (the full pack's networks hold thousands). */
    private final java.util.Map<Long, List<double[]>> rwCells = new java.util.HashMap<>();
    public int rwSegments;
    /** Which readers answered (roadweaver, mca, millenaire) and which were present but failed: the full pack's check that the reflection holds. */
    public final List<String> read = new ArrayList<>(), unreadable = new ArrayList<>();
    private final List<AABB> towns = new ArrayList<>();
    public int rwRoads, townsSeen;

    /** A reader for one snap over the rect x0..x1, z0..z1 (RoadWeaver's roads and the towns there are read once, here). */
    public Road(ServerLevel level, int x0, int z0, int x1, int z1) {
        this.level = level;
        this.worn = new java.util.HashSet<>(Wear.get(level).worn.keySet());
        readRoadWeaver(x0, z0, x1, z1);
        readTowns(x0, z0, x1, z1);
    }

    /** What kind of road this column is (NONE if it isn't one). */
    public int at(int x, int z) {
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        BlockPos pos = new BlockPos(x, y, z);
        String id = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
        if (id.equals("minecraft:dirt_path")) return PATH;
        if (Wear.TRMT_IDS.contains(id)) return TRMT;
        if (worn.contains(pos.asLong())) return WORN;
        List<double[]> cell = rwCells.get(cellKey(x >> 4, z >> 4));
        if (cell != null) for (double[] p : cell) { double dx = x + 0.5 - p[0], dz = z + 0.5 - p[1]; if (dx * dx + dz * dz <= p[2] * p[2]) return RW; }
        if (STREET.contains(id) && inTown(pos)) return TOWN;
        return NONE;
    }

    private boolean inTown(BlockPos pos) {
        for (AABB b : towns) if (b.contains(pos.getX() + 0.5, b.minY + 0.5, pos.getZ() + 0.5)) return true;
        try { if (level.structureManager().getStructureWithPieceAt(pos, StructureTags.VILLAGE).isValid()) return true; } catch (RuntimeException ignored) {}
        return false;
    }

    private void readRoadWeaver(int x0, int z0, int x1, int z1) {
        try {
            Class<?> c = Class.forName("net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage");
            Method q = c.getMethod("queryRect", ServerLevel.class, int.class, int.class, int.class, int.class);
            List<?> roads = (List<?>) q.invoke(null, level, x0, z0, x1, z1);
            for (Object rd : roads) {
                rwRoads++;
                int width = (Integer) rd.getClass().getMethod("width").invoke(rd);
                for (Object seg : (List<?>) rd.getClass().getMethod("roadSegmentList").invoke(rd)) {
                    BlockPos m = (BlockPos) seg.getClass().getMethod("middlePos").invoke(seg);
                    double[] pt = {m.getX() + 0.5, m.getZ() + 0.5, Math.max(1, width / 2.0 + 0.5)};
                    rwSegments++;
                    for (int cx = (int) Math.floor(pt[0] - pt[2]) >> 4; cx <= (int) Math.floor(pt[0] + pt[2]) >> 4; cx++)
                        for (int cz = (int) Math.floor(pt[1] - pt[2]) >> 4; cz <= (int) Math.floor(pt[1] + pt[2]) >> 4; cz++)
                            rwCells.computeIfAbsent(cellKey(cx, cz), k -> new ArrayList<>()).add(pt);
                }
            }
            read.add("roadweaver");
        } catch (ClassNotFoundException absent) {
            // RoadWeaver isn't loaded: no roads of its own
        } catch (ReflectiveOperationException | RuntimeException x) {
            unreadable.add("roadweaver");
            Routes.LOG.info("[forgeward_routes] road: RoadWeaver's roads unreadable ({}), left out", x.getClass().getSimpleName());
        }
    }

    private void readTowns(int x0, int z0, int x1, int z1) {
        AABB area = new AABB(x0 - 64, level.getMinBuildHeight(), z0 - 64, x1 + 64, level.getMaxBuildHeight(), z1 + 64);
        try {   // MCA: VillageManager.get(level), each Village's getBox() (BlockBoxExtended, a BoundingBox)
            Class<?> vm = Class.forName("net.conczin.mca.server.world.data.VillageManager");
            Object mgr = vm.getMethod("get", ServerLevel.class).invoke(null, level);
            for (Object v : (Iterable<?>) mgr) {
                Object box = v.getClass().getMethod("getBox").invoke(v);
                if (box instanceof net.minecraft.world.level.levelgen.structure.BoundingBox bb) addTown(AABB.of(bb).inflate(4), area);
            }
            read.add("mca");
        } catch (ClassNotFoundException absent) {
        } catch (ReflectiveOperationException | RuntimeException x) {
            unreadable.add("mca");
            Routes.LOG.info("[forgeward_routes] road: MCA's villages unreadable ({}), left out", x.getClass().getSimpleName());
        }
        try {   // Millenaire: VillageSavedData.get(level).getVillageManager().getAllVillages(), each Village's computeBounds()
            Class<?> sd = Class.forName("org.millenaire.village.VillageSavedData");
            Object data = sd.getMethod("get", ServerLevel.class).invoke(null, level);
            Object mgr = data.getClass().getMethod("getVillageManager").invoke(data);
            for (Object v : (java.util.Collection<?>) mgr.getClass().getMethod("getAllVillages").invoke(mgr)) {
                Object b = v.getClass().getMethod("computeBounds").invoke(v);
                if (b instanceof AABB bb) addTown(bb.inflate(4), area);
            }
            read.add("millenaire");
        } catch (ClassNotFoundException absent) {
        } catch (ReflectiveOperationException | RuntimeException x) {
            unreadable.add("millenaire");
            Routes.LOG.info("[forgeward_routes] road: Millenaire's villages unreadable ({}), left out", x.getClass().getSimpleName());
        }
    }

    private static long cellKey(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    private void addTown(AABB b, AABB area) {
        if (!b.intersects(area)) return;
        towns.add(new AABB(b.minX, -1e9, b.minZ, b.maxX, 1e9, b.maxZ));
        townsSeen++;
    }
}
