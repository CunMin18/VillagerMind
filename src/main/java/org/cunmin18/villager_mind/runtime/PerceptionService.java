package org.cunmin18.villager_mind.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.data.VillagerMindState;
import org.cunmin18.villager_mind.worldpatch.WorldPatchEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Builds factual snapshots. It never writes goals, inferred enemies, or imaginary world state. */
final class PerceptionService {
    private static final Gson GSON = new Gson();

    private PerceptionService() {
    }

    static String snapshot(ServerLevel level, Villager villager, AgentState state) {
        JsonObject root = new JsonObject();
        VillagerMindState.Binding binding = VillagerMindState.get(villager.getUUID());
        root.addProperty("agent_name", binding == null ? villager.getName().getString() : binding.displayName());
        root.addProperty("agent_uuid", villager.getUUID().toString());
        root.addProperty("dimension", level.dimension().identifier().toString());
        root.addProperty("x", villager.getX());
        root.addProperty("y", villager.getY());
        root.addProperty("z", villager.getZ());
        root.addProperty("health", villager.getHealth());
        root.addProperty("max_health", villager.getMaxHealth());
        root.addProperty("on_fire", villager.isOnFire());
        root.addProperty("in_water", villager.isInWater());
        root.addProperty("can_see_sky", level.canSeeSky(villager.blockPosition().above()));
        root.addProperty("light", level.getMaxLocalRawBrightness(villager.blockPosition()));
        root.addProperty("day_time", Math.floorMod(level.getOverworldClockTime(), 24_000L));
        root.addProperty("raining", level.isRaining());
        root.addProperty("identity_contract",
                "觉醒的独立村民人格；像玩家一样思考、交谈、行动和改造世界；不执行原版工作、闲逛或求偶循环");
        JsonArray values = new JsonArray();
        values.add("survival_and_personal_agency");
        values.add("honor_player_and_agent_commitments");
        values.add("build_a_capable_safe_and_meaningful_village_civilization");
        values.add("learn_create_and_improve_the_shared_world");
        values.add("support_voluntary_future_generations_only_when_living_conditions_are_mature");
        root.add("long_horizon_values_not_a_checklist", values);
        root.add("runtime_state", state.toJson(level.getGameTime()));
        addVillage(level, villager, root);
        addBlocks(level, villager, root);
        addVerifiedBreakTargets(level, villager, state, root);
        addExplorationSites(level, villager, root);
        addReachableBuildSites(level, villager, state, root);
        addEntities(level, villager, root);
        addItems(level, villager, root);
        AgentCollective.addObservation(level, villager.getUUID(), root, level.getGameTime());
        root.add("public_worldpatches", JsonParser.parseString(WorldPatchEngine.get().summaryJson()));
        root.addProperty("worldpatch_bootstrap_required", !WorldPatchEngine.get().hasEnabledPrograms());
        root.addProperty("decision_contract",
                "Submit one complete 1-8 step mission. Every coordinate, entity, item and block must come from this snapshot. "
                        + "Do not collect or mine without a named mission need. Do not chase unseen or underground entities. "
                        + "Break only coordinates in runtime_verified_break_targets; ordinary nearby logs may be buildings. "
                        + "If no safe resource exists, physically MOVE to runtime_verified_exploration_sites before observing again. "
                        + "WorldPatch is public shared world logic; install once, invoke deliberately, then verify effects. "
                        + "Act as an awakened individual, preserve personality continuity, and never choose a vanilla villager routine.");
        return GSON.toJson(root);
    }

    static String dialogueSnapshot(ServerLevel level, Villager villager, AgentState state) {
        JsonObject root = new JsonObject();
        root.addProperty("agent_uuid", villager.getUUID().toString());
        root.addProperty("health", villager.getHealth());
        root.addProperty("on_fire", villager.isOnFire());
        root.addProperty("active_action", state.action == null ? "none" : state.action.kind().name().toLowerCase());
        root.addProperty("emergency_active", state.emergency != null);
        root.add("runtime_state", state.toJson(level.getGameTime()));
        AgentCollective.addObservation(level, villager.getUUID(), root, level.getGameTime());
        return GSON.toJson(root);
    }

    static String verificationSummary(ServerLevel level, Villager villager, JsonObject args) {
        JsonObject result = new JsonObject();
        String subject = string(args, "subject", "village");
        result.addProperty("subject", subject);
        switch (subject) {
            case "position" -> {
                BlockPos pos = new BlockPos(integer(args, "x", villager.getBlockX()),
                        integer(args, "y", villager.getBlockY()), integer(args, "z", villager.getBlockZ()));
                result.addProperty("x", pos.getX());
                result.addProperty("y", pos.getY());
                result.addProperty("z", pos.getZ());
                result.addProperty("block", blockId(level, pos));
                result.addProperty("block_above", blockId(level, pos.above()));
                result.addProperty("can_see_sky", level.canSeeSky(pos.above()));
                result.addProperty("distance", Math.sqrt(villager.distanceToSqr(pos.getCenter())));
            }
            case "entity" -> {
                UUID id = parseUuid(string(args, "target_uuid", ""));
                Entity entity = id == null ? null : level.getEntity(id);
                Identifier typeId = Identifier.tryParse(string(args, "entity_type", ""));
                double radius = Math.max(2.0, Math.min(24.0, number(args, "radius", 16.0)));
                if (entity == null && typeId != null) {
                    entity = level.getEntitiesOfClass(LivingEntity.class, villager.getBoundingBox().inflate(radius),
                                    candidate -> candidate.isAlive() && candidate != villager
                                            && BuiltInRegistries.ENTITY_TYPE.getKey(candidate.getType()).equals(typeId)
                                            && AgentRuntime.canPerceive(villager, candidate))
                            .stream().min(Comparator.comparingDouble(villager::distanceToSqr)).orElse(null);
                }
                result.addProperty("requested_uuid", id == null ? "" : id.toString());
                result.addProperty("requested_type", typeId == null ? "" : typeId.toString());
                result.addProperty("present", entity != null && entity.isAlive());
                if (entity != null && entity.isAlive()) {
                    result.addProperty("uuid", entity.getUUID().toString());
                    result.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
                    result.addProperty("distance", Math.sqrt(villager.distanceToSqr(entity)));
                    if (entity instanceof LivingEntity living) result.addProperty("health", living.getHealth());
                }
            }
            case "item" -> {
                Identifier id = Identifier.tryParse(string(args, "item", ""));
                Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
                double radius = Math.max(2.0, Math.min(24.0, number(args, "radius", 12.0)));
                List<ItemEntity> observed = item == null ? List.of() : level.getEntitiesOfClass(ItemEntity.class,
                        villager.getBoundingBox().inflate(radius), entity -> entity.isAlive() && entity.getItem().is(item));
                int nearbyCount = observed.stream().mapToInt(entity -> entity.getItem().getCount()).sum();
                int inventoryCount = item == null ? 0 : villager.getInventory().countItem(item);
                String location = string(args, "location", "either");
                boolean exists = switch (location) {
                    case "ground" -> nearbyCount > 0;
                    case "inventory" -> inventoryCount > 0;
                    default -> nearbyCount > 0 || inventoryCount > 0;
                };
                result.addProperty("item", id == null ? "invalid" : id.toString());
                result.addProperty("location", location);
                result.addProperty("nearby_count", nearbyCount);
                result.addProperty("inventory_count", inventoryCount);
                result.addProperty("exists", exists);
                observed.stream().min(Comparator.comparingDouble(villager::distanceToSqr)).ifPresent(entity -> {
                    result.addProperty("nearest_uuid", entity.getUUID().toString());
                    result.addProperty("nearest_distance", Math.sqrt(villager.distanceToSqr(entity)));
                });
            }
            case "patch" -> result.add("registry", JsonParser.parseString(WorldPatchEngine.get().summaryJson()));
            default -> addVillage(level, villager, result);
        }
        return GSON.toJson(result);
    }

    private static void addVillage(ServerLevel level, Villager villager, JsonObject root) {
        AABB area = villager.getBoundingBox().inflate(16.0);
        List<Villager> villagers = level.getEntitiesOfClass(Villager.class, area, Entity::isAlive);
        JsonObject metrics = new JsonObject();
        metrics.addProperty("villagers", villagers.size());
        metrics.addProperty("adults", villagers.stream().filter(entity -> !entity.isBaby()).count());
        metrics.addProperty("children", villagers.stream().filter(Villager::isBaby).count());
        int beds = 0;
        int doors = 0;
        int farmland = 0;
        int workstations = 0;
        BlockPos center = villager.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-8, -3, -8), center.offset(8, 3, 8))) {
            String path = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
            if (path.contains("bed")) beds++;
            if (path.contains("door")) doors++;
            if (path.equals("farmland")) farmland++;
            if (isWorkstation(path)) workstations++;
        }
        metrics.addProperty("beds", beds / 2);
        metrics.addProperty("doors", doors / 2);
        metrics.addProperty("farmland", farmland);
        metrics.addProperty("workstations", workstations);
        root.add("village_metrics", metrics);
        JsonArray inventory = new JsonArray();
        for (int slot = 0; slot < villager.getInventory().getContainerSize(); slot++) {
            ItemStack stack = villager.getInventory().getItem(slot);
            if (stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            item.addProperty("count", stack.getCount());
            inventory.add(item);
        }
        root.add("inventory", inventory);
    }

    private static void addBlocks(ServerLevel level, Villager villager, JsonObject root) {
        BlockPos center = villager.blockPosition();
        Map<String, Integer> palette = new LinkedHashMap<>();
        List<BlockPoint> points = new ArrayList<>();
        for (BlockPos cursor : BlockPos.betweenClosed(center.offset(-8, -4, -8), center.offset(8, 4, 8))) {
            BlockState state = level.getBlockState(cursor);
            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            palette.merge(id, 1, Integer::sum);
            if (!state.isAir() && interesting(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath())) {
                points.add(new BlockPoint(cursor.immutable(), id, category(id),
                        villager.distanceToSqr(cursor.getCenter())));
            }
        }
        JsonArray paletteValues = new JsonArray();
        palette.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(20)
                .forEach(entry -> {
                    JsonObject value = new JsonObject();
                    value.addProperty("block", entry.getKey());
                    value.addProperty("count", entry.getValue());
                    paletteValues.add(value);
                });
        root.add("local_block_palette", paletteValues);
        JsonArray pointValues = new JsonArray();
        points.stream().sorted(Comparator.comparingDouble(BlockPoint::distanceSqr)).limit(64).forEach(point -> {
            JsonObject value = new JsonObject();
            value.addProperty("block", point.blockId());
            value.addProperty("category", point.category());
            value.addProperty("x", point.pos().getX());
            value.addProperty("y", point.pos().getY());
            value.addProperty("z", point.pos().getZ());
            value.addProperty("distance", Math.sqrt(point.distanceSqr()));
            pointValues.add(value);
        });
        root.add("nearby_block_points", pointValues);
        root.addProperty("block_below", blockId(level, center.below()));
        root.addProperty("block_at_feet", blockId(level, center));
        root.addProperty("block_at_head", blockId(level, center.above()));
    }

    private static void addReachableBuildSites(ServerLevel level, Villager villager, AgentState state, JsonObject root) {
        BlockPos center = villager.blockPosition();
        List<BlockPos> geometric = new ArrayList<>();
        for (BlockPos cursor : BlockPos.betweenClosed(center.offset(-8, -2, -8), center.offset(8, 2, 8))) {
            if (!buildable(level, cursor)) continue;
            geometric.add(cursor.immutable());
        }
        geometric.sort(Comparator.comparingDouble(pos -> pos.distSqr(center)));
        state.observedBuildSites.clear();
        JsonArray sites = new JsonArray();
        int pathChecks = 0;
        for (BlockPos target : geometric) {
            if (pathChecks++ >= 48 || sites.size() >= 16) break;
            BlockPos stand = nearbyReachableStand(level, villager, target);
            if (stand == null) continue;
            JsonObject value = new JsonObject();
            value.addProperty("x", target.getX());
            value.addProperty("y", target.getY());
            value.addProperty("z", target.getZ());
            value.addProperty("stand_x", stand.getX());
            value.addProperty("stand_y", stand.getY());
            value.addProperty("stand_z", stand.getZ());
            value.addProperty("distance", Math.sqrt(target.distSqr(center)));
            boolean sheltered = !level.canSeeSky(target.above());
            value.addProperty("sheltered", sheltered);
            value.addProperty("door_nearby", hasDoorNearby(level, target, 4));
            JsonArray bedFacings = new JsonArray();
            for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                BlockPos head = target.relative(direction);
                if (buildable(level, head) && !level.canSeeSky(head.above())) {
                    bedFacings.add(direction.getName());
                }
            }
            value.add("bed_facing_options", bedFacings);
            sites.add(value);
            state.observedBuildSites.add(siteKey(target));
        }
        root.add("runtime_verified_reachable_build_sites", sites);
    }

    private static void addVerifiedBreakTargets(ServerLevel level, Villager villager, AgentState state, JsonObject root) {
        BlockPos center = villager.blockPosition();
        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos cursor : BlockPos.betweenClosed(center.offset(-22, -6, -22), center.offset(22, 12, 22))) {
            if (cursor.distSqr(center) <= 24.0 * 24.0
                    && BreakTargetPolicy.isPotentialResource(level.getBlockState(cursor))) {
                candidates.add(cursor.immutable());
            }
        }
        candidates.sort(Comparator.<BlockPos>comparingInt(pos ->
                        BreakTargetPolicy.isWoodResource(level.getBlockState(pos)) ? 0 : 1)
                .thenComparingDouble(pos -> pos.distSqr(center)));
        state.observedBreakTargets.clear();
        JsonArray targets = new JsonArray();
        List<String> summaries = new ArrayList<>();
        int checked = 0;
        for (BlockPos target : candidates) {
            if (checked++ >= 256 || targets.size() >= 24) break;
            BreakTargetPolicy.Assessment assessment = BreakTargetPolicy.assess(level, villager, target, true);
            if (!assessment.allowed()) continue;
            JsonObject value = new JsonObject();
            value.addProperty("block", assessment.blockId());
            value.addProperty("resource_kind", assessment.resourceKind());
            value.addProperty("x", target.getX());
            value.addProperty("y", target.getY());
            value.addProperty("z", target.getZ());
            value.addProperty("distance", Math.sqrt(target.distSqr(center)));
            value.addProperty("natural_tree", assessment.naturalTree());
            value.addProperty("structure_risk", assessment.structureRisk());
            value.addProperty("path_reachable", true);
            value.addProperty("stand_x", assessment.stand().getX());
            value.addProperty("stand_y", assessment.stand().getY());
            value.addProperty("stand_z", assessment.stand().getZ());
            value.addProperty("connected_logs", assessment.connectedLogs());
            value.addProperty("nearby_leaves", assessment.nearbyLeaves());
            targets.add(value);
            summaries.add(assessment.blockId() + "@" + BreakTargetPolicy.key(target)
                    + " stand=" + BreakTargetPolicy.key(assessment.stand()));
            state.observedBreakTargets.put(BreakTargetPolicy.key(target),
                    new AgentState.BreakAuthorization(assessment.blockId(), assessment.stand(),
                            assessment.naturalTree(), assessment.structureRisk()));
        }
        root.add("runtime_verified_break_targets", targets);
        VillagerMind.LOGGER.info("[AgentPerception {}] runtime_verified_break_targets={} checked={} [{}]",
                villager.getUUID(), targets.size(), checked, String.join("; ", summaries));
    }

    private static void addExplorationSites(ServerLevel level, Villager villager, JsonObject root) {
        BlockPos center = villager.blockPosition();
        int[][] offsets = {
                {12, 0}, {-12, 0}, {0, 12}, {0, -12},
                {10, 10}, {10, -10}, {-10, 10}, {-10, -10},
                {18, 0}, {-18, 0}, {0, 18}, {0, -18}
        };
        JsonArray sites = new JsonArray();
        java.util.Set<String> accepted = new java.util.LinkedHashSet<>();
        for (int[] offset : offsets) {
            if (sites.size() >= 8) break;
            BlockPos stand = nearbyReachableStand(level, villager, center.offset(offset[0], 0, offset[1]));
            if (stand == null || !accepted.add(siteKey(stand))) continue;
            JsonObject value = new JsonObject();
            value.addProperty("x", stand.getX());
            value.addProperty("y", stand.getY());
            value.addProperty("z", stand.getZ());
            value.addProperty("distance", Math.sqrt(stand.distSqr(center)));
            value.addProperty("path_reachable", true);
            value.addProperty("purpose", "move_here_to_refresh_perception_beyond_current_area");
            sites.add(value);
        }
        root.add("runtime_verified_exploration_sites", sites);
    }

    private static BlockPos nearbyReachableStand(ServerLevel level, Villager villager, BlockPos target) {
        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos cursor : BlockPos.betweenClosed(target.offset(-3, -2, -3), target.offset(3, 2, 3))) {
            if (cursor.equals(target) || !standable(level, cursor) || cursor.distSqr(target) > 20.25) continue;
            candidates.add(cursor.immutable());
        }
        candidates.sort(Comparator.comparingDouble(pos -> pos.distSqr(villager.blockPosition())));
        for (BlockPos candidate : candidates) {
            if (villager.distanceToSqr(candidate.getCenter()) <= 2.25) return candidate;
            Path path = villager.getNavigation().createPath(candidate, 0);
            if (path != null && path.canReach()) return candidate;
        }
        return null;
    }

    private static boolean buildable(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).canBeReplaced()
                && level.getBlockState(pos.above()).canBeReplaced()
                && !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
    }

    private static boolean standable(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                && !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
    }

    private static boolean hasDoorNearby(ServerLevel level, BlockPos center, int radius) {
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-radius, -2, -radius),
                center.offset(radius, 3, radius))) {
            if (BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath().contains("door")) return true;
        }
        return false;
    }

    private static String siteKey(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private static void addEntities(ServerLevel level, Villager villager, JsonObject root) {
        JsonArray entities = new JsonArray();
        level.getEntitiesOfClass(LivingEntity.class, villager.getBoundingBox().inflate(24.0),
                        entity -> entity != villager && entity.isAlive() && AgentRuntime.canPerceive(villager, entity))
                .stream().sorted(Comparator.comparingDouble(villager::distanceToSqr)).limit(32)
                .forEach(entity -> entities.add(entity(level, villager, entity)));
        root.add("nearby_living_entities", entities);
        JsonArray threats = new JsonArray();
        level.getEntitiesOfClass(LivingEntity.class, villager.getBoundingBox().inflate(16.0),
                        entity -> AgentRuntime.isThreat(villager, entity))
                .stream().sorted(Comparator.comparingDouble(villager::distanceToSqr)).limit(12)
                .forEach(entity -> threats.add(entity(level, villager, entity)));
        root.add("visible_threats", threats);
    }

    private static void addItems(ServerLevel level, Villager villager, JsonObject root) {
        JsonArray items = new JsonArray();
        level.getEntitiesOfClass(ItemEntity.class, villager.getBoundingBox().inflate(16.0),
                        entity -> entity.isAlive() && !entity.getItem().is(VillagerMind.PROGRAMMABLE_ITEM))
                .stream().sorted(Comparator.comparingDouble(villager::distanceToSqr)).limit(16)
                .forEach(entity -> {
                    JsonObject value = new JsonObject();
                    value.addProperty("uuid", entity.getUUID().toString());
                    value.addProperty("item", BuiltInRegistries.ITEM.getKey(entity.getItem().getItem()).toString());
                    value.addProperty("count", entity.getItem().getCount());
                    value.addProperty("distance", Math.sqrt(villager.distanceToSqr(entity)));
                    items.add(value);
                });
        root.add("nearby_items", items);
    }

    private static JsonObject entity(ServerLevel level, Villager observer, LivingEntity entity) {
        JsonObject value = new JsonObject();
        value.addProperty("uuid", entity.getUUID().toString());
        value.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        value.addProperty("name", entity.getName().getString());
        value.addProperty("x", entity.getX());
        value.addProperty("y", entity.getY());
        value.addProperty("z", entity.getZ());
        value.addProperty("health", entity.getHealth());
        value.addProperty("distance", Math.sqrt(observer.distanceToSqr(entity)));
        value.addProperty("line_of_sight", observer.hasLineOfSight(entity));
        value.addProperty("relationship", VillagerMindState.get(entity.getUUID()) != null ? "agent"
                : AgentRuntime.isThreat(observer, entity) ? "threat" : "neutral");
        if (entity instanceof ServerPlayer player) {
            value.addProperty("player_mode", player.gameMode.getGameModeForPlayer().getName());
            value.addProperty("detectable", AgentRuntime.canPerceive(observer, player));
        }
        return value;
    }

    private static boolean interesting(String path) {
        return path.contains("bed") || path.contains("door") || path.contains("bell")
                || path.contains("chest") || path.contains("barrel") || path.contains("farmland")
                || path.contains("water") || path.contains("lava") || path.contains("fire")
                || path.contains("ore") || path.contains("log") || path.contains("torch")
                || path.contains("lantern") || isWorkstation(path);
    }

    private static boolean isWorkstation(String path) {
        return path.contains("composter") || path.contains("lectern") || path.contains("blast_furnace")
                || path.contains("smoker") || path.contains("brewing_stand") || path.contains("cartography_table")
                || path.contains("fletching_table") || path.contains("loom") || path.contains("smithing_table")
                || path.contains("stonecutter");
    }

    private static String category(String id) {
        String path = id.substring(id.indexOf(':') + 1);
        if (path.contains("lava") || path.contains("fire")) return "hazard";
        if (path.contains("ore")) return "resource";
        if (path.contains("log")) return "unverified_wood_not_authorized_for_breaking";
        if (path.contains("water")) return "water";
        if (path.contains("farmland")) return "food_production";
        if (path.contains("chest") || path.contains("barrel")) return "storage";
        if (path.contains("torch") || path.contains("lantern")) return "lighting";
        return "village_infrastructure";
    }

    private static String blockId(ServerLevel level, BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static String string(JsonObject object, String key, String fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsString();
    }

    private static int integer(JsonObject object, String key, int fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsInt();
    }

    private static double number(JsonObject object, String key, double fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsDouble();
    }

    private record BlockPoint(BlockPos pos, String blockId, String category, double distanceSqr) {
    }
}
