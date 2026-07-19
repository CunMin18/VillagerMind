package org.cunmin18.villager_mind.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.util.DefaultRandomPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.worldpatch.WorldPatchEngine;

import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** Owns physical execution. A planner never receives success until this class observes it in-world. */
final class ActionExecutor {
    private static final Set<String> PROTECTED_BLOCK_FRAGMENTS = Set.of(
            "bed", "bell", "door", "composter", "lectern", "blast_furnace", "smoker",
            "brewing_stand", "cartography_table", "fletching_table", "loom", "smithing_table",
            "stonecutter", "chest", "barrel"
    );
    private static final Set<String> BULK_TERRAIN = Set.of(
            "dirt", "grass_block", "stone", "deepslate", "sand", "gravel", "netherrack"
    );

    private ActionExecutor() {
    }

    static StartResult start(ServerLevel level, Villager villager, AgentState state, AgentMission.Step step) {
        JsonObject args = step.arguments();
        return switch (step.action()) {
            case MOVE -> startMove(level, villager, args, false, SessionKind.MOVE);
            case LOOK -> startLook(villager, args);
            case BREAK_BLOCK -> startBreak(level, villager, state, step, args);
            case PLACE_BLOCK -> startPlace(level, villager, args);
            case PICKUP_ITEM -> startPickup(level, villager, args);
            case CRAFT_ITEM -> StartResult.immediate(craftItem(level, villager, args));
            case USE_ITEM -> startUseItem(level, villager, args);
            case ATTACK_ENTITY -> startAttack(level, villager, args);
            case SPEAK -> StartResult.immediate(AgentRuntime.speak(level, villager,
                    string(args, "message", "")));
            case INSTALL_PATCH -> {
                JsonElement patch = args.get("patch_json");
                String json = patch == null ? "" : patch.isJsonPrimitive()
                        ? patch.getAsString() : patch.toString();
                WorldPatchEngine.PatchResult result = WorldPatchEngine.get().install(json, false);
                if (result.success() && !result.normalizedJson().isBlank()) {
                    String id = JsonParser.parseString(result.normalizedJson()).getAsJsonObject()
                            .get("id").getAsString();
                    WorldPatchEngine.get().firePatchInstalled(level, villager, id);
                }
                yield StartResult.immediate(new Outcome(result.success(), result.message()));
            }
            case INVOKE_PATCH -> {
                WorldPatchEngine.PatchResult result = WorldPatchEngine.get().invoke(
                        level, villager, string(args, "patch_id", ""));
                yield StartResult.immediate(new Outcome(result.success(), result.message()));
            }
            case DELEGATE -> StartResult.immediate(delegate(level, villager, args));
            case REPORT -> {
                String report = AgentCollective.report(level, villager, string(args, "project_id", ""),
                        string(args, "status", "working"), string(args, "evidence", ""));
                yield StartResult.immediate(new Outcome(!report.contains("failed"), report));
            }
            case WAIT -> {
                int ticks = clamp(integer(args, "ticks", 20), 1, 200);
                villager.getNavigation().stop();
                yield StartResult.started(new Session(SessionKind.WAIT, null, null, "", "",
                        villager.blockPosition(), level.getGameTime(), ticks, false));
            }
            case OBSERVE -> StartResult.immediate(observe(level, villager, args));
        };
    }

    static StartResult startEmergency(ServerLevel level, Villager villager,
                                      AgentState.EmergencyDirective directive) {
        Entity target = directive.targetId() == null ? null : level.getEntity(directive.targetId());
        return switch (directive.type()) {
            case FLEE -> startFlee(level, villager, target);
            case FIGHT -> target instanceof LivingEntity living
                    ? startAttackTarget(level, villager, living, true)
                    : StartResult.immediate(Outcome.failure("emergency target is gone"));
            case INTERCEPT -> target instanceof LivingEntity living
                    ? StartResult.started(new Session(SessionKind.INTERCEPT, null, living.getUUID(), "", "",
                    villager.blockPosition(), level.getGameTime(), 0, true))
                    : StartResult.immediate(Outcome.failure("player is no longer detectable"));
            case EXTINGUISH -> startExtinguish(level, villager);
        };
    }

    static Outcome tick(ServerLevel level, Villager villager, Session session) {
        long elapsed = level.getGameTime() - session.startedAt;
        if (elapsed > (session.emergency ? 240L : 600L)) {
            abort(level, villager, session);
            return Outcome.failure("action timed out without world evidence");
        }
        return switch (session.kind) {
            case MOVE, FLEE -> tickMove(level, villager, session);
            case LOOK -> tickLook(level, villager, session);
            case BREAK -> tickBreak(level, villager, session);
            case PLACE -> tickPlace(level, villager, session);
            case PICKUP -> tickPickup(level, villager, session);
            case USE_ITEM -> tickUseItem(level, villager, session);
            case ATTACK -> tickAttack(level, villager, session);
            case INTERCEPT -> tickIntercept(level, villager, session);
            case EXTINGUISH -> tickExtinguish(level, villager, session);
            case WAIT -> elapsed >= session.waitTicks
                    ? Outcome.success("wait completed after " + elapsed + " ticks") : null;
        };
    }

    static void abort(ServerLevel level, Villager villager, Session session) {
        if (session != null && session.kind == SessionKind.BREAK && session.blockPos != null) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
        }
        if (session != null && session.kind == SessionKind.USE_ITEM) restoreHand(villager, session);
        villager.getNavigation().stop();
    }

    private static StartResult startMove(ServerLevel level, Villager villager, JsonObject args,
                                         boolean emergency, SessionKind kind) {
        BlockPos target = position(args);
        if (villager.blockPosition().distSqr(target) > 32.0 * 32.0) {
            return StartResult.immediate(Outcome.failure("move target is farther than 32 blocks"));
        }
        if (Math.abs(target.getY() - villager.getBlockY()) > 10) {
            return StartResult.immediate(Outcome.failure("move target has an unsafe vertical difference"));
        }
        BlockPos navigationTarget = standable(level, target) ? target : interactionStand(level, villager, target, 3);
        if (navigationTarget == null) {
            return StartResult.immediate(Outcome.failure("no standable position exists beside move target"));
        }
        boolean accepted = navigateExact(villager, navigationTarget, emergency ? 1.15 : 0.72);
        if (!accepted) return StartResult.immediate(Outcome.failure("navigation found no complete path to target"));
        Session session = new Session(kind, navigationTarget.immutable(), null, "", "",
                villager.blockPosition(), level.getGameTime(), 0, emergency);
        session.requestedPos = target.immutable();
        session.lastNavigationAttemptAt = level.getGameTime();
        return StartResult.started(session);
    }

    private static StartResult startLook(Villager villager, JsonObject args) {
        BlockPos target = position(args);
        if (villager.blockPosition().distSqr(target) > 24.0 * 24.0) {
            return StartResult.immediate(Outcome.failure("look target is farther than perception range"));
        }
        villager.getNavigation().stop();
        return StartResult.started(new Session(SessionKind.LOOK, target.immutable(), null, "", "",
                villager.blockPosition(), villager.level().getGameTime(), 0, false));
    }

    private static StartResult startBreak(ServerLevel level, Villager villager, AgentState agentState,
                                          AgentMission.Step step, JsonObject args) {
        BlockPos target = position(args);
        BlockState state = level.getBlockState(target);
        if (villager.blockPosition().distSqr(target) > 24.0 * 24.0) {
            return StartResult.immediate(Outcome.failure("break target is farther than 24 blocks"));
        }
        if (state.isAir() || state.getDestroySpeed(level, target) < 0 || level.getBlockEntity(target) != null) {
            return StartResult.immediate(Outcome.failure("break target is air, unbreakable, or a block entity"));
        }
        String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        String expected = string(args, "expected_block", "");
        if (expected.isBlank() || !blockId.equals(expected)) {
            return StartResult.immediate(Outcome.failure("break requires exact expected_block; observed " + blockId));
        }
        AgentState.BreakAuthorization authorization = agentState.observedBreakTargets.get(BreakTargetPolicy.key(target));
        if (authorization == null || !authorization.blockId().equals(blockId)) {
            return StartResult.immediate(Outcome.failure(
                    "break target is not authorized by the latest runtime_verified_break_targets snapshot"));
        }
        BreakTargetPolicy.Assessment live = BreakTargetPolicy.assess(level, villager, target, true);
        if (!live.allowed()) {
            return StartResult.immediate(Outcome.failure("break target failed live safety validation: " + live.reason()));
        }
        String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        if (PROTECTED_BLOCK_FRAGMENTS.stream().anyMatch(path::contains)) {
            return StartResult.immediate(Outcome.failure("protected village infrastructure cannot be dismantled"));
        }
        if (BULK_TERRAIN.contains(path) && !bool(args, "construction_clearance", false)) {
            return StartResult.immediate(Outcome.failure("bulk terrain mining requires an explicit construction_clearance need"));
        }
        String materialNeed = string(args, "material_need", "").strip();
        if (!concreteText(materialNeed, 4) && !bool(args, "construction_clearance", false)) {
            return StartResult.immediate(Outcome.failure("break rejected: no concrete material_need"));
        }
        Session session = new Session(SessionKind.BREAK, target.immutable(), null, blockId, "",
                villager.blockPosition(), level.getGameTime(), 0, false);
        session.navigationPos = live.stand();
        return StartResult.started(session);
    }

    private static StartResult startPlace(ServerLevel level, Villager villager, JsonObject args) {
        BlockPos target = position(args);
        Identifier id = Identifier.tryParse(string(args, "block", ""));
        Optional<Block> block = id == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(id);
        if (block.isEmpty()) return StartResult.immediate(Outcome.failure("unknown block id"));
        if (villager.blockPosition().distSqr(target) > 24.0 * 24.0) {
            return StartResult.immediate(Outcome.failure("place target is farther than 24 blocks"));
        }
        if (!level.getBlockState(target).canBeReplaced()) {
            return StartResult.immediate(Outcome.failure("place destination is occupied"));
        }
        String facingName = string(args, "facing", "north");
        if (block.get() instanceof BedBlock) {
            Direction facing = Direction.byName(facingName);
            if (facing == null || facing.getAxis().isVertical()) facing = Direction.NORTH;
            BlockPos head = target.relative(facing);
            boolean supported = !level.getBlockState(target.below()).getCollisionShape(level, target.below()).isEmpty()
                    && !level.getBlockState(head.below()).getCollisionShape(level, head.below()).isEmpty();
            boolean sheltered = !level.canSeeSky(target.above()) && !level.canSeeSky(head.above());
            if (!level.getBlockState(head).canBeReplaced()) {
                return StartResult.immediate(Outcome.failure("bed head destination is occupied"));
            }
            if (!supported || !sheltered || !hasDoorNearby(level, target)) {
                return StartResult.immediate(Outcome.failure(
                        "bed placement requires supported floor, roof and a nearby door; build or choose a real room"));
            }
        }
        if (villager.getInventory().countItem(block.get().asItem()) <= 0) {
            return StartResult.immediate(Outcome.failure("required block is not in villager inventory"));
        }
        Session session = new Session(SessionKind.PLACE, target.immutable(), null,
                id.toString(), "", villager.blockPosition(), level.getGameTime(), 0, false);
        session.facing = facingName;
        session.navigationPos = interactionStand(level, villager, target, 3);
        if (villager.distanceToSqr(target.getCenter()) > 20.25 && session.navigationPos == null) {
            return StartResult.immediate(Outcome.failure("no standable interaction point exists beside placement site"));
        }
        return StartResult.started(session);
    }

    private static StartResult startPickup(ServerLevel level, Villager villager, JsonObject args) {
        String requestedId = string(args, "item", "");
        Identifier id = Identifier.tryParse(requestedId);
        Optional<Item> item = id == null ? Optional.empty() : BuiltInRegistries.ITEM.getOptional(id);
        if (item.isEmpty() || item.get() == VillagerMind.PROGRAMMABLE_ITEM) {
            return StartResult.immediate(Outcome.failure("pickup requires an exact observed non-programmable item"));
        }
        if (!concreteText(string(args, "need", ""), 4)) {
            return StartResult.immediate(Outcome.failure("pickup rejected: no concrete need"));
        }
        double radius = clamp(number(args, "radius", 12.0), 2.0, 24.0);
        ItemEntity target = level.getEntitiesOfClass(ItemEntity.class, villager.getBoundingBox().inflate(radius),
                        entity -> entity.isAlive() && entity.getItem().is(item.get()))
                .stream().min(Comparator.comparingDouble(villager::distanceToSqr)).orElse(null);
        if (target == null) return StartResult.immediate(Outcome.failure("requested item is not observed nearby"));
        return StartResult.started(new Session(SessionKind.PICKUP, null, target.getUUID(), "", requestedId,
                villager.blockPosition(), level.getGameTime(), 0, false));
    }

    private static StartResult startUseItem(ServerLevel level, Villager villager, JsonObject args) {
        String requestedId = string(args, "item", "");
        Identifier id = Identifier.tryParse(requestedId);
        Optional<Item> item = id == null ? Optional.empty() : BuiltInRegistries.ITEM.getOptional(id);
        if (item.isEmpty()) return StartResult.immediate(Outcome.failure("use_item requires an exact valid item id"));
        int slot = -1;
        ItemStack source = ItemStack.EMPTY;
        for (int index = 0; index < villager.getInventory().getContainerSize(); index++) {
            ItemStack candidate = villager.getInventory().getItem(index);
            if (!candidate.isEmpty() && candidate.is(item.get())) {
                slot = index;
                source = candidate;
                break;
            }
        }
        if (slot < 0) return StartResult.immediate(Outcome.failure("requested use_item is not in villager inventory"));
        Consumable consumable = source.get(DataComponents.CONSUMABLE);
        if (consumable == null) return StartResult.immediate(Outcome.failure("requested item is not consumable"));
        FoodProperties food = source.get(DataComponents.FOOD);
        Session session = new Session(SessionKind.USE_ITEM, null, null, "", requestedId,
                villager.blockPosition(), level.getGameTime(), Math.max(1, consumable.consumeTicks()), false);
        session.inventorySlot = slot;
        session.inventoryCountBefore = countItemById(villager, requestedId);
        session.healthBefore = villager.getHealth();
        session.foodNutrition = food == null ? 0 : food.nutrition();
        session.previousHand = villager.getMainHandItem().copy();
        villager.getNavigation().stop();
        villager.setItemInHand(InteractionHand.MAIN_HAND, source.copyWithCount(1));
        villager.startUsingItem(InteractionHand.MAIN_HAND);
        return StartResult.started(session);
    }

    private static Outcome tickUseItem(ServerLevel level, Villager villager, Session session) {
        long elapsed = level.getGameTime() - session.startedAt;
        if (elapsed < session.waitTicks) return null;
        ItemStack source = villager.getInventory().getItem(session.inventorySlot);
        if (source.isEmpty() || !BuiltInRegistries.ITEM.getKey(source.getItem()).toString().equals(session.itemId)) {
            restoreHand(villager, session);
            return Outcome.failure("consumable inventory source changed before use completed");
        }
        ItemStack remainder = villager.getMainHandItem().finishUsingItem(level, villager);
        source.shrink(1);
        if (source.isEmpty()) villager.getInventory().setItem(session.inventorySlot, ItemStack.EMPTY);
        villager.getInventory().setChanged();
        if (session.foodNutrition > 0 && villager.getHealth() < villager.getMaxHealth()) {
            villager.heal(Math.max(1.0F, session.foodNutrition * 0.5F));
        }
        if (!remainder.isEmpty()) villager.getInventory().addItem(remainder.copy());
        int countAfter = countItemById(villager, session.itemId);
        float healthAfter = villager.getHealth();
        restoreHand(villager, session);
        return Outcome.success("consumed " + session.itemId + "; inventory " + session.inventoryCountBefore
                + "->" + countAfter + "; health " + session.healthBefore + "->" + healthAfter);
    }

    private static void restoreHand(Villager villager, Session session) {
        villager.stopUsingItem();
        villager.setItemInHand(InteractionHand.MAIN_HAND,
                session.previousHand == null ? ItemStack.EMPTY : session.previousHand);
    }

    private static Outcome observe(ServerLevel level, Villager villager, JsonObject args) {
        if ("position".equals(string(args, "subject", ""))
                && args.has("x") && args.has("y") && args.has("z")
                && villager.distanceToSqr(position(args).getCenter()) > 36.0) {
            return Outcome.failure("remote position observation rejected; MOVE to the site before observing");
        }
        String evidence = PerceptionService.verificationSummary(level, villager, args);
        if (!bool(args, "require_present", false)) return Outcome.success(evidence);
        try {
            JsonObject result = JsonParser.parseString(evidence).getAsJsonObject();
            return result.has("exists") && result.get("exists").getAsBoolean()
                    ? Outcome.success(evidence) : Outcome.failure("observation requirement not met: " + evidence);
        } catch (RuntimeException exception) {
            return Outcome.failure("observation evidence could not be verified");
        }
    }

    private static StartResult startAttack(ServerLevel level, Villager villager, JsonObject args) {
        String targetText = string(args, "target_uuid", "");
        Entity target = null;
        if (!targetText.isBlank()) {
            try {
                target = level.getEntity(UUID.fromString(targetText));
            } catch (IllegalArgumentException ignored) {
                return StartResult.immediate(Outcome.failure("invalid target_uuid"));
            }
        } else {
            Identifier type = Identifier.tryParse(string(args, "entity_type", ""));
            if (type != null) {
                target = level.getEntitiesOfClass(LivingEntity.class, villager.getBoundingBox().inflate(16.0),
                                entity -> entity.isAlive() && BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).equals(type))
                        .stream().filter(entity -> Math.abs(entity.getY() - villager.getY()) <= 5.0)
                        .filter(villager::hasLineOfSight)
                        .min(Comparator.comparingDouble(villager::distanceToSqr)).orElse(null);
            }
        }
        if (!(target instanceof LivingEntity living)) {
            return StartResult.immediate(Outcome.failure("attack target is not currently observed"));
        }
        return startAttackTarget(level, villager, living, false);
    }

    private static StartResult startAttackTarget(ServerLevel level, Villager villager,
                                                 LivingEntity target, boolean emergency) {
        if (!target.isAlive() || villager.distanceToSqr(target) > 16.0 * 16.0
                || Math.abs(target.getY() - villager.getY()) > 5.0 || !villager.hasLineOfSight(target)) {
            return StartResult.immediate(Outcome.failure("attack target is outside safe visible pursuit range"));
        }
        if (target instanceof Creeper) {
            return StartResult.immediate(Outcome.failure("meleeing a creeper violates survival"));
        }
        if (!AgentRuntime.canAttack(villager, target)) {
            return StartResult.immediate(Outcome.failure("attack is not authorized by current evidence"));
        }
        return StartResult.started(new Session(SessionKind.ATTACK, null, target.getUUID(), "", "",
                villager.blockPosition(), level.getGameTime(), 0, emergency));
    }

    private static StartResult startFlee(ServerLevel level, Villager villager, Entity threat) {
        List<Vec3> candidates = new ArrayList<>();
        if (threat != null) {
            for (int attempt = 0; attempt < 12; attempt++) {
                Vec3 candidate = DefaultRandomPos.getPosAway(villager, 12, 6, threat.position());
                if (candidate != null) candidates.add(candidate);
            }
        }
        Vec3 destination = candidates.stream().max(Comparator.comparingDouble(candidate ->
                retreatScore(level, villager, threat, candidate))).orElse(null);
        if (destination == null && threat != null) {
            Vec3 away = villager.position().subtract(threat.position());
            if (away.lengthSqr() > 0.001) destination = villager.position().add(away.normalize().scale(10.0));
        }
        if (destination == null) return StartResult.immediate(Outcome.failure("no safe retreat route found"));
        BlockPos target = BlockPos.containing(destination);
        JsonObject args = new JsonObject();
        args.addProperty("x", target.getX());
        args.addProperty("y", target.getY());
        args.addProperty("z", target.getZ());
        return startMove(level, villager, args, true, SessionKind.FLEE);
    }

    private static double retreatScore(ServerLevel level, Villager villager, Entity threat, Vec3 candidate) {
        BlockPos pos = BlockPos.containing(candidate);
        double score = threat == null ? 0.0 : threat.distanceToSqr(candidate);
        score += level.getMaxLocalRawBrightness(pos) * 1.5;
        if (!level.canSeeSky(pos.above())) score += 18.0;
        if (hasDoorNearby(level, pos)) score += 24.0;
        score -= Math.abs(candidate.y - villager.getY()) * 3.0;
        return score;
    }

    private static boolean hasDoorNearby(ServerLevel level, BlockPos center) {
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-3, -1, -3), center.offset(3, 2, 3))) {
            if (BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath().contains("door")) return true;
        }
        return false;
    }

    private static StartResult startExtinguish(ServerLevel level, Villager villager) {
        BlockPos center = villager.blockPosition();
        BlockPos water = null;
        double best = Double.MAX_VALUE;
        for (BlockPos cursor : BlockPos.betweenClosed(center.offset(-12, -4, -12), center.offset(12, 4, 12))) {
            if (!level.getFluidState(cursor).is(FluidTags.WATER)) continue;
            double distance = cursor.distSqr(center);
            if (distance < best) {
                water = cursor.immutable();
                best = distance;
            }
        }
        if (water == null) {
            villager.clearFire();
            return StartResult.immediate(Outcome.success("no water route existed; emergency self-extinguish completed"));
        }
        boolean accepted = navigateExact(villager, water, 1.0);
        if (!accepted) return StartResult.immediate(Outcome.failure("no path to nearby water"));
        return StartResult.started(new Session(SessionKind.EXTINGUISH, water, null, "", "",
                center, level.getGameTime(), 0, true));
    }

    private static Outcome tickMove(ServerLevel level, Villager villager, Session session) {
        if (villager.distanceToSqr(session.blockPos.getCenter()) <= 2.25) {
            villager.getNavigation().stop();
            return Outcome.success((session.kind == SessionKind.FLEE ? "safe retreat reached " : "destination reached ")
                    + session.blockPos.toShortString());
        }
        if (villager.getNavigation().isDone()
                && level.getGameTime() - session.lastNavigationAttemptAt >= 10L) {
            boolean accepted = navigateExact(villager, session.blockPos, session.emergency ? 1.15 : 0.72);
            session.lastNavigationAttemptAt = level.getGameTime();
            if (!accepted) session.navigationFailures++;
            if (session.navigationFailures >= 3) return Outcome.failure("navigation rejected complete route 3 times");
        }
        return null;
    }

    private static Outcome tickLook(ServerLevel level, Villager villager, Session session) {
        villager.getLookControl().setLookAt(session.blockPos.getCenter());
        return level.getGameTime() - session.startedAt >= 20L
                ? Outcome.success("looked at " + session.blockPos.toShortString()) : null;
    }

    private static Outcome tickBreak(ServerLevel level, Villager villager, Session session) {
        BlockState state = level.getBlockState(session.blockPos);
        if (state.isAir()) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
            return Outcome.success("verified block absent at " + session.blockPos.toShortString());
        }
        String currentId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if (!currentId.equals(session.blockId)) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
            return Outcome.failure("target block changed before break completed");
        }
        if (session.navigationPos == null) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
            return Outcome.failure("no verified interaction stand exists for block");
        }
        if (villager.distanceToSqr(session.navigationPos.getCenter()) > 2.25) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
            if (villager.getNavigation().isDone()
                    && level.getGameTime() - session.lastNavigationAttemptAt >= 10L) {
                boolean accepted = navigateExact(villager, session.navigationPos, 0.72);
                session.lastNavigationAttemptAt = level.getGameTime();
                if (!accepted) session.navigationFailures++;
            }
            if (session.navigationFailures >= 3) {
                level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
                return Outcome.failure("cannot reach verified interaction stand safely");
            }
            return null;
        }
        if (villager.distanceToSqr(session.blockPos.getCenter()) > 20.25) {
            level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
            return Outcome.failure("verified interaction stand is outside physical break reach");
        }
        villager.getNavigation().stop();
        villager.getLookControl().setLookAt(session.blockPos.getCenter());
        session.progressTicks++;
        int duration = Math.max(20, Math.min(240,
                (int) Math.ceil(state.getDestroySpeed(level, session.blockPos) * 30.0F)));
        level.destroyBlockProgress(villager.getId(), session.blockPos,
                Math.min(9, session.progressTicks * 10 / duration));
        if (session.progressTicks % 6 == 0) villager.swing(InteractionHand.MAIN_HAND);
        if (session.progressTicks < duration) return null;
        level.destroyBlockProgress(villager.getId(), session.blockPos, -1);
        BreakTargetPolicy.Assessment live = BreakTargetPolicy.assess(level, villager, session.blockPos, false);
        if (!live.allowed()) return Outcome.failure("break cancelled by final structure safety check: " + live.reason());
        boolean broken = level.destroyBlock(session.blockPos, true, villager, 512);
        return broken ? Outcome.success("block broken with normal drops at " + session.blockPos.toShortString())
                : Outcome.failure("world rejected block break");
    }

    private static Outcome tickPlace(ServerLevel level, Villager villager, Session session) {
        if (villager.distanceToSqr(session.blockPos.getCenter()) > 20.25) {
            if (villager.getNavigation().isDone()
                    && level.getGameTime() - session.lastNavigationAttemptAt >= 10L) {
                if (session.navigationPos == null) return Outcome.failure("no interaction stand position for placement");
                boolean accepted = navigateExact(villager, session.navigationPos, 0.72);
                session.lastNavigationAttemptAt = level.getGameTime();
                if (!accepted) session.navigationFailures++;
            }
            return session.navigationFailures >= 3 ? Outcome.failure("cannot reach placement site") : null;
        }
        Identifier id = Identifier.tryParse(session.blockId);
        Optional<Block> block = id == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(id);
        if (block.isEmpty() || !level.getBlockState(session.blockPos).canBeReplaced()) {
            return Outcome.failure("placement site or block changed before execution");
        }
        ItemStack consumed = villager.getInventory().removeItemType(block.get().asItem(), 1);
        if (consumed.isEmpty()) return Outcome.failure("block left villager inventory before placement");
        villager.getLookControl().setLookAt(session.blockPos.getCenter());
        villager.swing(InteractionHand.MAIN_HAND);
        boolean placed;
        if (block.get() instanceof BedBlock) {
            Direction facing = Direction.byName(session.facing);
            if (facing == null || facing.getAxis().isVertical()) facing = Direction.NORTH;
            BlockPos headPos = session.blockPos.relative(facing);
            if (!level.getBlockState(headPos).canBeReplaced()) {
                villager.getInventory().addItem(consumed);
                return Outcome.failure("bed head destination is occupied");
            }
            BlockState foot = block.get().defaultBlockState()
                    .setValue(BedBlock.FACING, facing).setValue(BedBlock.PART, BedPart.FOOT);
            BlockState head = block.get().defaultBlockState()
                    .setValue(BedBlock.FACING, facing).setValue(BedBlock.PART, BedPart.HEAD);
            placed = level.setBlockAndUpdate(session.blockPos, foot);
            if (placed && !level.setBlockAndUpdate(headPos, head)) {
                level.removeBlock(session.blockPos, false);
                placed = false;
            }
        } else {
            placed = level.setBlockAndUpdate(session.blockPos, block.get().defaultBlockState());
        }
        if (!placed) villager.getInventory().addItem(consumed);
        return placed ? Outcome.success("block placed and verified at " + session.blockPos.toShortString())
                : Outcome.failure("world rejected block placement");
    }

    private static Outcome tickPickup(ServerLevel level, Villager villager, Session session) {
        Entity entity = level.getEntity(session.entityId);
        if (!(entity instanceof ItemEntity item) || !item.isAlive()) {
            return Outcome.failure("pickup target disappeared before collection");
        }
        if (villager.distanceToSqr(item) > 2.25) {
            if (!item.onGround() && level.getGameTime() - session.startedAt < 40L) return null;
            if (villager.getNavigation().isDone()
                    && level.getGameTime() - session.lastNavigationAttemptAt >= 10L) {
                BlockPos stand = reachableInteractionStand(level, villager, item.blockPosition(), 4);
                if (stand == null) return Outcome.failure("no standable position exists beside requested item");
                boolean accepted = navigateExact(villager, stand, 0.72);
                session.lastNavigationAttemptAt = level.getGameTime();
                if (!accepted) session.navigationFailures++;
            }
            return session.navigationFailures >= 6 ? Outcome.failure("cannot reach requested item") : null;
        }
        Item collectedItem = item.getItem().getItem();
        int before = villager.getInventory().countItem(collectedItem);
        ItemStack remainder = villager.getInventory().addItem(item.getItem().copy());
        if (remainder.isEmpty()) item.discard(); else item.setItem(remainder);
        int after = villager.getInventory().countItem(collectedItem);
        return after > before ? Outcome.success("collected " + session.itemId + "; inventory increased by " + (after - before))
                : Outcome.failure("inventory did not accept requested item");
    }

    private static Outcome tickAttack(ServerLevel level, Villager villager, Session session) {
        Entity entity = level.getEntity(session.entityId);
        if (!(entity instanceof LivingEntity target) || !target.isAlive()) {
            return session.hits > 0 ? Outcome.success("combat target defeated after " + session.hits + " hit(s)")
                    : Outcome.failure("combat target disappeared before engagement");
        }
        if (target instanceof Creeper || !AgentRuntime.canAttack(villager, target)) {
            return Outcome.failure("attack authorization ended");
        }
        if (target.distanceToSqr(Vec3.atCenterOf(session.origin)) > 18.0 * 18.0
                || Math.abs(target.getY() - session.origin.getY()) > 6.0) {
            return Outcome.failure("target left bounded pursuit area; no cave chase performed");
        }
        villager.getLookControl().setLookAt(target, 35.0F, 35.0F);
        if (villager.distanceToSqr(target) <= 6.25) {
            villager.getNavigation().stop();
            if (level.getGameTime() - session.lastActionAt >= 20L) {
                villager.swing(InteractionHand.MAIN_HAND);
                if (target.hurtServer(level, level.damageSources().mobAttack(villager), 2.0F)) session.hits++;
                session.lastActionAt = level.getGameTime();
            }
        } else if (villager.hasLineOfSight(target)) {
            villager.getNavigation().moveTo(target, 0.82);
        } else {
            return Outcome.failure("target is no longer visible; blind pursuit rejected");
        }
        return null;
    }

    private static Outcome tickIntercept(ServerLevel level, Villager villager, Session session) {
        Entity entity = level.getEntity(session.entityId);
        if (!(entity instanceof LivingEntity target) || !target.isAlive() || !AgentRuntime.canPerceive(villager, target)) {
            return Outcome.failure("intercept target is no longer detectable");
        }
        villager.getLookControl().setLookAt(target, 35.0F, 35.0F);
        if (villager.distanceToSqr(target) <= 9.0) {
            villager.getNavigation().stop();
            return Outcome.success("physically intercepted and faced target " + target.getUUID());
        }
        if (!villager.getNavigation().moveTo(target, 0.88)) session.navigationFailures++;
        return session.navigationFailures >= 3 ? Outcome.failure("cannot safely intercept player") : null;
    }

    private static Outcome tickExtinguish(ServerLevel level, Villager villager, Session session) {
        if (!villager.isOnFire()) return Outcome.success("fire extinguished");
        if (!level.getFluidState(session.blockPos).is(FluidTags.WATER)) {
            return Outcome.failure("extinguishing water is no longer present");
        }
        if (villager.isInWater()) return Outcome.success("entered water and extinguished fire");
        if (villager.getNavigation().isDone()
                && level.getGameTime() - session.lastNavigationAttemptAt >= 10L) {
            if (!navigateExact(villager, session.blockPos, 1.0)) session.navigationFailures++;
            session.lastNavigationAttemptAt = level.getGameTime();
        }
        return session.navigationFailures >= 3 ? Outcome.failure("cannot reach extinguishing water") : null;
    }

    private static Outcome delegate(ServerLevel level, Villager villager, JsonObject args) {
        UUID target;
        try {
            target = UUID.fromString(string(args, "target_uuid", ""));
        } catch (IllegalArgumentException exception) {
            return Outcome.failure("delegate target_uuid is invalid");
        }
        String result = AgentCollective.delegate(level, villager, string(args, "project_id", ""),
                string(args, "objective", ""), target, string(args, "deliverable", ""));
        return new Outcome(!result.contains("failed"), result);
    }

    private static Outcome craftItem(ServerLevel level, Villager villager, JsonObject args) {
        Identifier outputId = Identifier.tryParse(string(args, "item", ""));
        Optional<Item> output = outputId == null ? Optional.empty() : BuiltInRegistries.ITEM.getOptional(outputId);
        if (output.isEmpty()) return Outcome.failure("craft_item output id is unknown");
        int requested = clamp(integer(args, "count", 1), 1, 16);
        String path = outputId.getPath();
        List<IngredientNeed> ingredients = new java.util.ArrayList<>();
        int outputPerBatch;
        if (path.endsWith("_planks")) {
            String wood = path.substring(0, path.length() - "_planks".length());
            outputPerBatch = 4;
            int batches = (requested + outputPerBatch - 1) / outputPerBatch;
            ingredients.add(new IngredientNeed(item -> {
                String itemPath = BuiltInRegistries.ITEM.getKey(item).getPath();
                return itemPath.equals(wood + "_log") || itemPath.equals(wood + "_wood")
                        || itemPath.equals("stripped_" + wood + "_log")
                        || itemPath.equals("stripped_" + wood + "_wood");
            }, batches, wood + " logs"));
        } else if (path.equals("stick")) {
            outputPerBatch = 4;
            ingredients.add(anyPath("_planks", 2 * ((requested + 3) / 4), "planks"));
        } else if (path.equals("crafting_table")) {
            outputPerBatch = 1;
            ingredients.add(anyPath("_planks", 4 * requested, "planks"));
        } else if (path.equals("chest")) {
            outputPerBatch = 1;
            ingredients.add(anyPath("_planks", 8 * requested, "planks"));
        } else if (path.equals("bread")) {
            outputPerBatch = 1;
            ingredients.add(exact("minecraft:wheat", 3 * requested));
        } else if (path.endsWith("_bed")) {
            outputPerBatch = 1;
            String color = path.substring(0, path.length() - "_bed".length());
            ingredients.add(exact("minecraft:" + color + "_wool", 3 * requested));
            ingredients.add(anyPath("_planks", 3 * requested, "planks"));
        } else if (path.equals("shears")) {
            outputPerBatch = 1;
            ingredients.add(exact("minecraft:iron_ingot", 2 * requested));
        } else if (path.equals("torch")) {
            outputPerBatch = 4;
            int batches = (requested + 3) / 4;
            ingredients.add(exact("minecraft:stick", batches));
            ingredients.add(new IngredientNeed(item -> {
                String id = BuiltInRegistries.ITEM.getKey(item).toString();
                return id.equals("minecraft:coal") || id.equals("minecraft:charcoal");
            }, batches, "coal or charcoal"));
        } else if (path.equals("furnace")) {
            outputPerBatch = 1;
            ingredients.add(exact("minecraft:cobblestone", 8 * requested));
        } else {
            return Outcome.failure("craft_item recipe is not supported for " + outputId);
        }
        for (IngredientNeed need : ingredients) {
            int available = countMatching(villager, need.predicate);
            if (available < need.count) {
                return Outcome.failure("craft_item lacks " + need.description + ": need " + need.count
                        + ", have " + available);
            }
        }
        ingredients.forEach(need -> consumeMatching(villager, need.predicate, need.count));
        int produced = Math.min(16, ((requested + outputPerBatch - 1) / outputPerBatch) * outputPerBatch);
        ItemStack remainder = villager.getInventory().addItem(new ItemStack(output.get(), produced));
        if (!remainder.isEmpty()) villager.spawnAtLocation(level, remainder);
        return Outcome.success("crafted " + produced + " " + outputId);
    }

    private static IngredientNeed exact(String itemId, int count) {
        return new IngredientNeed(item -> BuiltInRegistries.ITEM.getKey(item).toString().equals(itemId), count, itemId);
    }

    private static IngredientNeed anyPath(String suffix, int count, String description) {
        return new IngredientNeed(item -> BuiltInRegistries.ITEM.getKey(item).getPath().endsWith(suffix), count, description);
    }

    private static int countMatching(Villager villager, Predicate<Item> predicate) {
        int count = 0;
        for (int slot = 0; slot < villager.getInventory().getContainerSize(); slot++) {
            ItemStack stack = villager.getInventory().getItem(slot);
            if (!stack.isEmpty() && predicate.test(stack.getItem())) count += stack.getCount();
        }
        return count;
    }

    private static int countItemById(Villager villager, String requestedId) {
        int count = 0;
        for (int slot = 0; slot < villager.getInventory().getContainerSize(); slot++) {
            ItemStack stack = villager.getInventory().getItem(slot);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(requestedId)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static void consumeMatching(Villager villager, Predicate<Item> predicate, int requested) {
        int remaining = requested;
        for (int slot = 0; slot < villager.getInventory().getContainerSize() && remaining > 0; slot++) {
            ItemStack stack = villager.getInventory().getItem(slot);
            if (stack.isEmpty() || !predicate.test(stack.getItem())) continue;
            int consumed = Math.min(remaining, stack.getCount());
            stack.shrink(consumed);
            remaining -= consumed;
            if (stack.isEmpty()) villager.getInventory().setItem(slot, ItemStack.EMPTY);
        }
        villager.getInventory().setChanged();
    }

    private static BlockPos interactionStand(ServerLevel level, Villager villager, BlockPos target, int radius) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockPos candidate = target.offset(dx, dy, dz);
                    if (!standable(level, candidate)) continue;
                    if (candidate.distSqr(target) > 20.25) continue;
                    double distance = villager.blockPosition().distSqr(candidate);
                    if (distance < bestDistance) {
                        best = candidate.immutable();
                        bestDistance = distance;
                    }
                }
            }
        }
        return best;
    }

    private static BlockPos reachableInteractionStand(ServerLevel level, Villager villager, BlockPos target, int radius) {
        List<BlockPos> candidates = new ArrayList<>();
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = target.offset(dx, dy, dz);
                    if (standable(level, candidate) && candidate.distSqr(target) <= 20.25) {
                        candidates.add(candidate.immutable());
                    }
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

    /** Coordinate navigation accepts partial paths; destructive work requires an exact reachable endpoint. */
    private static boolean navigateExact(Villager villager, BlockPos target, double speed) {
        Path path = villager.getNavigation().createPath(target, 0);
        return path != null && path.canReach() && villager.getNavigation().moveTo(path, speed);
    }

    private static boolean standable(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                && !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
    }

    private static BlockPos position(JsonObject args) {
        return new BlockPos(integer(args, "x", 0), integer(args, "y", 0), integer(args, "z", 0));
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

    private static boolean bool(JsonObject object, String key, boolean fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsBoolean();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean concreteText(String value, int minimumCodePoints) {
        if (value == null) return false;
        String compact = value.strip().replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", "");
        return compact.codePointCount(0, compact.length()) >= minimumCodePoints;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    enum SessionKind {
        MOVE,
        FLEE,
        LOOK,
        BREAK,
        PLACE,
        PICKUP,
        USE_ITEM,
        ATTACK,
        INTERCEPT,
        EXTINGUISH,
        WAIT
    }

    static final class Session {
        private final SessionKind kind;
        private final BlockPos blockPos;
        private final UUID entityId;
        private final String blockId;
        private final String itemId;
        private final BlockPos origin;
        private final long startedAt;
        private final int waitTicks;
        private final boolean emergency;
        private BlockPos navigationPos;
        private BlockPos requestedPos;
        private String facing = "north";
        private int navigationFailures;
        private long lastNavigationAttemptAt = Long.MIN_VALUE / 4L;
        private int progressTicks;
        private int hits;
        private long lastActionAt;
        private int inventorySlot = -1;
        private int inventoryCountBefore;
        private int foodNutrition;
        private float healthBefore;
        private ItemStack previousHand = ItemStack.EMPTY;

        private Session(SessionKind kind, BlockPos blockPos, UUID entityId, String blockId, String itemId,
                        BlockPos origin, long startedAt, int waitTicks, boolean emergency) {
            this.kind = kind;
            this.blockPos = blockPos;
            this.entityId = entityId;
            this.blockId = blockId;
            this.itemId = itemId;
            this.origin = origin;
            this.startedAt = startedAt;
            this.waitTicks = waitTicks;
            this.emergency = emergency;
        }

        SessionKind kind() {
            return kind;
        }

        boolean emergency() {
            return emergency;
        }
    }

    record Outcome(boolean success, String evidence) {
        static Outcome success(String evidence) {
            return new Outcome(true, evidence);
        }

        static Outcome failure(String evidence) {
            return new Outcome(false, evidence);
        }
    }

    record StartResult(Session session, Outcome immediate) {
        static StartResult started(Session session) {
            return new StartResult(session, null);
        }

        static StartResult immediate(Outcome outcome) {
            return new StartResult(null, outcome);
        }
    }

    private record IngredientNeed(Predicate<Item> predicate, int count, String description) {
    }
}
