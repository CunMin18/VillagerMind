package org.cunmin18.villager_mind.runtime;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Path;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Server-owned authorization for destructive Agent actions. A block being visible is deliberately
 * insufficient: it must look like a real resource, not village construction, and have a path-tested
 * adjacent interaction position.
 */
final class BreakTargetPolicy {
    private static final Set<String> PROTECTED_FRAGMENTS = Set.of(
            "bed", "bell", "door", "composter", "lectern", "blast_furnace", "smoker",
            "brewing_stand", "cartography_table", "fletching_table", "loom", "smithing_table",
            "stonecutter", "chest", "barrel", "shulker_box"
    );

    private BreakTargetPolicy() {
    }

    static boolean isPotentialResource(BlockState state) {
        if (state.isAir()) return false;
        String path = path(state);
        return isLog(path) || isOre(path) || path.equals("ancient_debris");
    }

    static boolean isWoodResource(BlockState state) {
        return isLog(path(state));
    }

    static Assessment assess(ServerLevel level, Villager villager, BlockPos target, boolean requireReachableStand) {
        BlockState targetState = level.getBlockState(target);
        if (!isPotentialResource(targetState)) return Assessment.rejected("block is not a supported raw resource");
        if (targetState.getDestroySpeed(level, target) < 0 || level.getBlockEntity(target) != null) {
            return Assessment.rejected("block is unbreakable or owns persistent data");
        }

        String blockId = BuiltInRegistries.BLOCK.getKey(targetState.getBlock()).toString();
        String targetPath = path(targetState);
        TreeEvidence tree = isLog(targetPath) ? treeEvidence(level, target) : TreeEvidence.NONE;
        StructureEvidence structure = structureEvidence(level, target);
        String risk = structure.risk();

        if (isLog(targetPath) && !tree.naturalTree()) {
            return new Assessment(false, blockId, "wood", false, risk, null,
                    "log has no connected trunk and leaf canopy evidence", tree.connectedLogs(), tree.nearbyLeaves(),
                    structure.infrastructureBlocks(), structure.constructionBlocks());
        }
        if (!risk.equals("low")) {
            return new Assessment(false, blockId, isLog(targetPath) ? "wood" : "ore", tree.naturalTree(), risk,
                    null, "resource overlaps probable village construction", tree.connectedLogs(), tree.nearbyLeaves(),
                    structure.infrastructureBlocks(), structure.constructionBlocks());
        }

        BlockPos stand = requireReachableStand ? reachableInteractionStand(level, villager, target) : null;
        if (requireReachableStand && stand == null) {
            return new Assessment(false, blockId, isLog(targetPath) ? "wood" : "ore", tree.naturalTree(), risk,
                    null, "no path-tested adjacent interaction stand", tree.connectedLogs(), tree.nearbyLeaves(),
                    structure.infrastructureBlocks(), structure.constructionBlocks());
        }
        return new Assessment(true, blockId, isLog(targetPath) ? "wood" : "ore", tree.naturalTree(), risk,
                stand, "runtime verified", tree.connectedLogs(), tree.nearbyLeaves(),
                structure.infrastructureBlocks(), structure.constructionBlocks());
    }

    static String key(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private static BlockPos reachableInteractionStand(ServerLevel level, Villager villager, BlockPos target) {
        List<BlockPos> candidates = new ArrayList<>();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockPos candidate = target.offset(dx, dy, dz);
                    if (standable(level, candidate)) candidates.add(candidate.immutable());
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(pos -> pos.distSqr(villager.blockPosition())));
        for (BlockPos candidate : candidates) {
            if (villager.distanceToSqr(candidate.getCenter()) <= 2.25) return candidate;
            Path path = villager.getNavigation().createPath(candidate, 0);
            if (path != null && path.canReach()) return candidate;
        }
        return null;
    }

    private static boolean standable(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                && !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
    }

    private static TreeEvidence treeEvidence(ServerLevel level, BlockPos target) {
        int connected = 1;
        int minY = target.getY();
        int maxY = target.getY();
        for (int offset = 1; offset <= 7; offset++) {
            if (!isLog(path(level.getBlockState(target.above(offset))))) break;
            connected++;
            maxY = target.getY() + offset;
        }
        for (int offset = 1; offset <= 3; offset++) {
            if (!isLog(path(level.getBlockState(target.below(offset))))) break;
            connected++;
            minY = target.getY() - offset;
        }

        int leaves = 0;
        BlockPos lower = new BlockPos(target.getX() - 4, minY - 1, target.getZ() - 4);
        BlockPos upper = new BlockPos(target.getX() + 4, maxY + 5, target.getZ() + 4);
        for (BlockPos cursor : BlockPos.betweenClosed(lower, upper)) {
            if (isLeaves(path(level.getBlockState(cursor)))) leaves++;
        }
        boolean intactTrunk = connected >= 2 && leaves >= 4;
        boolean canopyEmbeddedRemainder = connected == 1 && leaves >= 12;
        return new TreeEvidence(intactTrunk || canopyEmbeddedRemainder, connected, leaves);
    }

    private static StructureEvidence structureEvidence(ServerLevel level, BlockPos target) {
        int infrastructure = 0;
        int construction = 0;
        for (BlockPos cursor : BlockPos.betweenClosed(target.offset(-4, -3, -4), target.offset(4, 3, 4))) {
            if (cursor.equals(target)) continue;
            String path = path(level.getBlockState(cursor));
            if (protectedInfrastructure(path)) infrastructure++;
            if (cursor.closerThan(target, 3.25) && constructionMaterial(path)) construction++;
        }
        return new StructureEvidence(infrastructure, construction);
    }

    private static boolean protectedInfrastructure(String path) {
        return PROTECTED_FRAGMENTS.stream().anyMatch(path::contains);
    }

    private static boolean constructionMaterial(String path) {
        return path.endsWith("_planks") || path.contains("stairs") || path.contains("slab")
                || path.contains("fence") || path.contains("wall") || path.contains("glass")
                || path.contains("brick") || path.contains("terracotta") || path.contains("concrete")
                || path.contains("wool") || path.contains("carpet") || path.contains("cobblestone")
                || path.contains("sandstone") || path.contains("packed_mud") || path.contains("quartz_block");
    }

    private static boolean isLog(String path) {
        return path.endsWith("_log") || path.endsWith("_stem");
    }

    private static boolean isLeaves(String path) {
        return path.endsWith("_leaves") || path.equals("azalea_leaves") || path.equals("flowering_azalea_leaves");
    }

    private static boolean isOre(String path) {
        return path.endsWith("_ore") || path.contains("_ore_");
    }

    private static String path(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    }

    record Assessment(boolean allowed, String blockId, String resourceKind, boolean naturalTree,
                      String structureRisk, BlockPos stand, String reason, int connectedLogs, int nearbyLeaves,
                      int nearbyInfrastructure, int nearbyConstructionBlocks) {
        static Assessment rejected(String reason) {
            return new Assessment(false, "", "", false, "high", null, reason, 0, 0, 0, 0);
        }
    }

    private record TreeEvidence(boolean naturalTree, int connectedLogs, int nearbyLeaves) {
        private static final TreeEvidence NONE = new TreeEvidence(false, 0, 0);
    }

    private record StructureEvidence(int infrastructureBlocks, int constructionBlocks) {
        String risk() {
            if (infrastructureBlocks > 0 || constructionBlocks >= 4) return "high";
            if (constructionBlocks >= 2) return "medium";
            return "low";
        }
    }
}
