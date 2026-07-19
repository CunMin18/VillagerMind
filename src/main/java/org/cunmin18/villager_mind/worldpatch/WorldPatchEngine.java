package org.cunmin18.villager_mind.worldpatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.data.VillagerMindState;
import org.cunmin18.villager_mind.item.ProgrammableItem;
import org.cunmin18.villager_mind.runtime.AgentRuntime;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * WorldPatch v2: a public, auditable world program registry. Validation, execution and receipts are
 * deliberately local; an LLM can author documents but never receives filesystem/JVM access.
 */
public final class WorldPatchEngine {
    private static final WorldPatchEngine INSTANCE = new WorldPatchEngine();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Pattern ID = Pattern.compile("[a-z0-9_./-]{1,64}");
    private static final Set<String> TRIGGERS = Set.of(
            "patch_installed", "agent_bound", "agent_invoke", "server_tick", "villager_hurt",
            "villager_death", "programmable_item_use", "custom_event"
    );
    private static final Set<String> CONDITIONS = Set.of(
            "health_below", "hostile_nearby", "entity_count", "time_between", "variable_compare",
            "random_chance", "goal_equals"
    );
    private static final Set<String> ACTIONS = Set.of(
            "apply_effect", "heal", "set_block", "set_blocks", "replace_region", "break_block",
            "spawn_entity", "broadcast_message", "give_programmable_item", "emit_event", "schedule_event",
            "set_variable", "add_variable", "give_item", "damage_entities", "repel_entities",
            "teleport_entities", "strike_lightning", "set_weather"
    );
    private static final Set<String> MUTATIONS = Set.of(
            "set_block", "set_blocks", "replace_region", "break_block", "spawn_entity", "give_item",
            "damage_entities", "repel_entities", "teleport_entities", "strike_lightning", "set_weather"
    );
    private static final Set<String> PROTECTED = Set.of(
            "bed", "bell", "door", "composter", "lectern", "blast_furnace", "smoker", "brewing_stand",
            "cartography_table", "fletching_table", "loom", "smithing_table", "stonecutter", "chest", "barrel"
    );
    private static final int MAX_PATCHES = 64;
    private static final int MAX_ACTIONS = 16;
    private static final int MAX_JSON = 65_536;
    private static final int MAX_MUTATIONS_PER_TICK = 256;

    private final Map<String, WorldPatchDefinition> patches = new LinkedHashMap<>();
    private final Map<String, Map<String, Double>> variables = new LinkedHashMap<>();
    private final Map<String, Integer> failures = new LinkedHashMap<>();
    private final Map<String, MutationBudget> budgets = new LinkedHashMap<>();
    private final Deque<ScheduledEvent> scheduled = new ArrayDeque<>();
    private final Deque<AuditEntry> audit = new ArrayDeque<>();
    private final Set<String> quarantineAnnounced = new HashSet<>();
    private final ThreadLocal<Integer> eventDepth = ThreadLocal.withInitial(() -> 0);
    private WorldPatchStore store;
    private MinecraftServer server;

    private WorldPatchEngine() {
    }

    public static WorldPatchEngine get() {
        return INSTANCE;
    }

    public synchronized void attachServer(MinecraftServer server) {
        if (this.server == server && store != null) return;
        this.server = server;
        patches.clear();
        variables.clear();
        failures.clear();
        budgets.clear();
        scheduled.clear();
        audit.clear();
        quarantineAnnounced.clear();
        store = new WorldPatchStore(server.getWorldPath(LevelResource.ROOT)
                .resolve("villager_mind").resolve("world_patches_v2.json"));
        for (WorldPatchDefinition patch : store.load().values()) {
            WorldPatchDefinition normalized = normalize(patch);
            Validation validation = validate(normalized);
            if (validation.success()) patches.put(normalized.id(), normalized);
            else VillagerMind.LOGGER.warn("Skipped invalid WorldPatch v2 {}: {}", normalized.id(), validation.message());
        }
        VillagerMind.LOGGER.info("Loaded {} WorldPatch v2 program(s)", patches.size());
    }

    public synchronized void detachServer(MinecraftServer server) {
        if (this.server != server) return;
        this.server = null;
        this.store = null;
        patches.clear();
        variables.clear();
        failures.clear();
        budgets.clear();
        scheduled.clear();
        audit.clear();
        quarantineAnnounced.clear();
    }

    public void tick(MinecraftServer server) {
        if (this.server != server) attachServer(server);
        processScheduled(server);
        for (ServerLevel level : server.getAllLevels()) {
            Entity actor = publicActor(level);
            if (actor != null) fire(level, actor, "server_tick", null, null);
        }
    }

    public synchronized PatchResult install(String json, boolean dryRun) {
        if (json == null || json.isBlank()) return PatchResult.failure("patch_json is empty");
        if (json.length() > MAX_JSON) return PatchResult.failure("patch_json exceeds 64 KiB");
        try {
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            WorldPatchDefinition parsed = GSON.fromJson(root, WorldPatchDefinition.class);
            if (parsed != null && !root.has("enabled")) {
                parsed = new WorldPatchDefinition(parsed.schemaVersion(), parsed.id(), parsed.goal(), true,
                        parsed.triggers(), parsed.conditions(), parsed.actions());
            }
            WorldPatchDefinition patch = normalize(parsed);
            Validation validation = validate(patch);
            if (!validation.success()) return PatchResult.failure(validation.message());
            if (!patches.containsKey(patch.id()) && patches.size() >= MAX_PATCHES) {
                return PatchResult.failure("WorldPatch registry reached 64 programs");
            }
            if (dryRun) return PatchResult.success("WorldPatch v2 dry-run passed: " + patch.id(), GSON.toJson(patch));
            WorldPatchDefinition previous = patches.put(patch.id(), patch);
            clearRuntimeState(patch.id());
            try {
                persist();
            } catch (IOException exception) {
                if (previous == null) patches.remove(patch.id()); else patches.put(patch.id(), previous);
                return PatchResult.failure("atomic persistence failed: " + exception.getMessage());
            }
            addAudit(patch.id(), "install", "ok");
            return PatchResult.success("installed public WorldPatch v2: " + patch.id(), GSON.toJson(patch));
        } catch (JsonParseException | IllegalStateException exception) {
            return PatchResult.failure("invalid WorldPatch JSON: " + exception.getMessage());
        }
    }

    public synchronized PatchResult disable(String id) {
        WorldPatchDefinition old = patches.get(id);
        if (old == null) return PatchResult.failure("unknown WorldPatch: " + id);
        WorldPatchDefinition disabled = new WorldPatchDefinition(old.schemaVersion(), old.id(), old.goal(), false,
                old.triggers(), old.conditions(), old.actions());
        patches.put(id, disabled);
        try {
            persist();
            addAudit(id, "disable", "ok");
            return PatchResult.success("disabled WorldPatch: " + id, GSON.toJson(disabled));
        } catch (IOException exception) {
            patches.put(id, old);
            return PatchResult.failure("disable persistence failed: " + exception.getMessage());
        }
    }

    public PatchResult invoke(ServerLevel level, Villager agent, String patchId) {
        WorldPatchDefinition patch;
        synchronized (this) {
            patch = patches.get(patchId);
        }
        if (patch == null) return PatchResult.failure("unknown WorldPatch: " + patchId);
        if (!patch.enabled()) return PatchResult.failure("WorldPatch is disabled: " + patchId);
        if (patch.triggers().stream().noneMatch(trigger -> "agent_invoke".equals(trigger.type()))) {
            return PatchResult.failure("WorldPatch does not declare agent_invoke: " + patchId);
        }
        FireReport report = fire(level, agent, "agent_invoke", patchId, null);
        if (report.failedActions > 0) return PatchResult.failure(report.evidence);
        if (report.successfulActions <= 0) {
            return PatchResult.failure("conditions did not match or no agent_invoke action executed: " + patchId);
        }
        return PatchResult.success("invoked " + patchId + "; successful actions=" + report.successfulActions
                + "; changes=" + report.worldChanges, GSON.toJson(patch));
    }

    public void firePatchInstalled(ServerLevel level, Entity author, String patchId) {
        fire(level, author, "patch_installed", patchId, null);
    }

    public void fireAgentBound(ServerLevel level, Villager villager) {
        fire(level, villager, "agent_bound", null, null);
    }

    public void fireVillagerHurt(Villager villager) {
        if (villager.level() instanceof ServerLevel level && VillagerMindState.get(villager.getUUID()) != null) {
            fire(level, villager, "villager_hurt", null, null);
        }
    }

    public void fireVillagerDeath(Villager villager) {
        if (villager.level() instanceof ServerLevel level && VillagerMindState.get(villager.getUUID()) != null) {
            fire(level, villager, "villager_death", null, null);
        }
    }

    public void fireProgrammableItem(ServerLevel level, Player player, String patchId) {
        FireReport report = fire(level, player, "programmable_item_use", patchId, null);
        if (report.successfulActions <= 0) {
            player.sendSystemMessage(Component.literal("§c[WorldPatch/" + patchId + "] " + report.evidence));
        }
    }

    public void fireCustomEvent(ServerLevel level, Entity actor, String event) {
        if (event != null && !event.isBlank()) fire(level, actor, "custom_event", null, truncate(event, 64));
    }

    public synchronized String summaryJson() {
        JsonArray values = new JsonArray();
        for (WorldPatchDefinition patch : patches.values()) {
            JsonObject value = new JsonObject();
            value.addProperty("id", patch.id());
            value.addProperty("goal", patch.goal());
            value.addProperty("enabled", patch.enabled());
            value.addProperty("max_consecutive_failures", failures.entrySet().stream()
                    .filter(entry -> entry.getKey().contains("\u0000" + patch.id() + "\u0000"))
                    .mapToInt(Map.Entry::getValue).max().orElse(0));
            JsonArray triggers = new JsonArray();
            patch.triggers().stream().map(WorldPatchDefinition.Trigger::type).distinct().forEach(triggers::add);
            JsonArray actions = new JsonArray();
            patch.actions().stream().map(action -> string(action, "type", "")).distinct().forEach(actions::add);
            value.add("triggers", triggers);
            value.add("actions", actions);
            values.add(value);
        }
        return GSON.toJson(values);
    }

    public synchronized boolean hasEnabledPrograms() {
        return patches.values().stream().anyMatch(WorldPatchDefinition::enabled);
    }

    public synchronized String auditJson() {
        return GSON.toJson(audit);
    }

    private FireReport fire(ServerLevel level, Entity actor, String triggerType,
                            String onlyPatchId, String customEvent) {
        int depth = eventDepth.get();
        if (depth >= 4) return FireReport.failure("event recursion limit reached");
        eventDepth.set(depth + 1);
        int successful = 0;
        int changes = 0;
        int failed = 0;
        String evidence = "no matching actions";
        try {
            for (WorldPatchDefinition patch : snapshot()) {
                if (!patch.enabled() || onlyPatchId != null && !onlyPatchId.equals(patch.id())) continue;
                if (!triggerMatches(level, patch, triggerType, customEvent) || !conditionsPass(level, actor, patch)) continue;
                List<JsonObject> broadcasts = new ArrayList<>();
                boolean patchFailed = false;
                String failureEvidence = "";
                int patchSuccessful = 0;
                int patchChanges = 0;
                for (JsonObject action : patch.actions()) {
                    if (!actionMatches(action, triggerType)) continue;
                    String type = string(action, "type", "");
                    if ("broadcast_message".equals(type)) {
                        broadcasts.add(action);
                        continue;
                    }
                    ActionReceipt receipt;
                    try {
                        receipt = execute(level, actor, patch, action);
                    } catch (RuntimeException exception) {
                        receipt = ActionReceipt.failure("action " + type + " threw "
                                + exception.getClass().getSimpleName() + ": " + exception.getMessage());
                    }
                    if (!receipt.success) {
                        patchFailed = true;
                        failureEvidence = receipt.evidence;
                        failed++;
                        break;
                    }
                    patchSuccessful++;
                    if (receipt.changed) patchChanges++;
                    evidence = receipt.evidence;
                }
                if (patchFailed) {
                    int count = recordFailure(level, patch, triggerType, failureEvidence);
                    addAudit(patch.id(), triggerType, "failure " + count + "/3: " + failureEvidence
                            + "; skipped broadcasts=" + broadcasts.size());
                    evidence = failureEvidence;
                } else {
                    resetFailure(level, patch.id(), triggerType);
                    for (JsonObject broadcast : broadcasts) {
                        ActionReceipt receipt = execute(level, actor, patch, broadcast);
                        if (receipt.success) patchSuccessful++;
                    }
                }
                successful += patchSuccessful;
                changes += patchChanges;
            }
        } finally {
            eventDepth.set(depth);
        }
        return new FireReport(successful, changes, failed, evidence);
    }

    private ActionReceipt execute(ServerLevel level, Entity actor, WorldPatchDefinition patch, JsonObject action) {
        String type = string(action, "type", "");
        if (MUTATIONS.contains(type) && !consumeBudget(level, 1)) {
            return ActionReceipt.failure("mutation budget exhausted for this tick");
        }
        return switch (type) {
            case "apply_effect" -> applyEffect(level, actor, action);
            case "heal" -> heal(actor, action);
            case "set_block" -> setBlock(level, actor, action);
            case "set_blocks" -> setBlocks(level, actor, action);
            case "replace_region" -> replaceRegion(level, actor, action);
            case "break_block" -> breakBlock(level, actor, action);
            case "spawn_entity" -> spawnEntity(level, actor, action);
            case "broadcast_message" -> broadcast(level, actor, patch, action);
            case "give_programmable_item" -> giveProgrammableItem(level, actor, patch, action);
            case "emit_event" -> emitEvent(level, actor, action);
            case "schedule_event" -> scheduleEvent(level, actor, patch, action);
            case "set_variable" -> setVariable(patch.id(), action, false);
            case "add_variable" -> setVariable(patch.id(), action, true);
            case "give_item" -> giveItem(level, actor, action);
            case "damage_entities" -> damage(level, actor, action);
            case "repel_entities" -> repel(level, actor, action);
            case "teleport_entities" -> teleport(level, actor, action);
            case "strike_lightning" -> lightning(level, actor, action);
            case "set_weather" -> weather(level, action);
            default -> ActionReceipt.failure("unsupported action " + type);
        };
    }

    private ActionReceipt applyEffect(ServerLevel level, Entity actor, JsonObject action) {
        Identifier id = Identifier.tryParse(string(action, "effect", ""));
        Optional<MobEffect> effect = id == null ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getOptional(id);
        if (effect.isEmpty()) return ActionReceipt.failure("unknown effect");
        List<LivingEntity> targets = targets(level, actor, action);
        if (targets.isEmpty()) return ActionReceipt.failure("effect has no targets");
        Holder<MobEffect> holder = BuiltInRegistries.MOB_EFFECT.wrapAsHolder(effect.get());
        int duration = clamp(integer(action, "duration", 200), 1, 1200);
        int amplifier = clamp(integer(action, "amplifier", 0), 0, 4);
        targets.forEach(target -> target.addEffect(new MobEffectInstance(holder, duration, amplifier), actor));
        return ActionReceipt.changed("applied effect to " + targets.size() + " target(s)");
    }

    private ActionReceipt heal(Entity actor, JsonObject action) {
        if (!(actor instanceof LivingEntity living)) return ActionReceipt.failure("heal actor is not living");
        float before = living.getHealth();
        living.heal((float) clamp(number(action, "amount", 2.0), 0.5, 20.0));
        return living.getHealth() > before ? ActionReceipt.changed("healed " + (living.getHealth() - before) + " health")
                : ActionReceipt.success("health already full");
    }

    private ActionReceipt setBlock(ServerLevel level, Entity actor, JsonObject action) {
        BlockPos pos = actionPosition(level, actor, action);
        BlockState state = blockState(action);
        if (pos == null || state == null) return ActionReceipt.failure("invalid block or position");
        String existingPath = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
        if (!bool(action, "allow_village_infrastructure", false)
                && PROTECTED.stream().anyMatch(existingPath::contains)) {
            return ActionReceipt.failure("set_block cannot replace protected village infrastructure");
        }
        if (!bool(action, "replace", false) && !level.getBlockState(pos).canBeReplaced()) {
            return ActionReceipt.failure("set_block destination is occupied");
        }
        return level.setBlockAndUpdate(pos, state) ? ActionReceipt.changed("set block at " + pos.toShortString())
                : ActionReceipt.failure("world rejected set_block");
    }

    private ActionReceipt setBlocks(ServerLevel level, Entity actor, JsonObject action) {
        JsonArray blocks = action.has("blocks") && action.get("blocks").isJsonArray()
                ? action.getAsJsonArray("blocks") : null;
        if (blocks == null || blocks.isEmpty() || blocks.size() > 128) {
            return ActionReceipt.failure("set_blocks requires 1-128 entries");
        }
        List<PlannedBlock> plan = new ArrayList<>();
        Set<BlockPos> unique = new HashSet<>();
        for (JsonElement element : blocks) {
            if (!element.isJsonObject()) return ActionReceipt.failure("set_blocks entry is not an object");
            JsonObject value = element.getAsJsonObject();
            BlockPos pos = actionPosition(level, actor, value);
            BlockState state = blockState(value);
            boolean replace = bool(value, "replace", bool(action, "replace", false));
            if (pos == null || state == null || !unique.add(pos)) {
                return ActionReceipt.failure("set_blocks preflight found invalid or duplicate entry");
            }
            if (!replace && !level.getBlockState(pos).canBeReplaced()) {
                return ActionReceipt.failure("set_blocks collision at " + pos.toShortString());
            }
            String existingPath = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
            if (!bool(action, "allow_village_infrastructure", false)
                    && PROTECTED.stream().anyMatch(existingPath::contains)) {
                return ActionReceipt.failure("set_blocks cannot replace protected infrastructure at " + pos.toShortString());
            }
            plan.add(new PlannedBlock(pos, state, level.getBlockState(pos)));
        }
        if (!consumeBudget(level, plan.size())) return ActionReceipt.failure("set_blocks exceeds tick mutation budget");
        int changed = 0;
        for (PlannedBlock block : plan) {
            if (!level.setBlockAndUpdate(block.pos, block.state)) {
                for (int index = changed - 1; index >= 0; index--) {
                    PlannedBlock rollback = plan.get(index);
                    level.setBlockAndUpdate(rollback.pos, rollback.previous);
                }
                return ActionReceipt.failure("atomic deployment failed and rolled back at " + block.pos.toShortString());
            }
            changed++;
        }
        return ActionReceipt.changed("deployed " + plan.size() + " block(s) atomically");
    }

    private ActionReceipt replaceRegion(ServerLevel level, Entity actor, JsonObject action) {
        Identifier fromId = Identifier.tryParse(string(action, "from_block", ""));
        Identifier toId = Identifier.tryParse(string(action, "to_block", ""));
        Optional<Block> from = fromId == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(fromId);
        Optional<Block> to = toId == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(toId);
        if (from.isEmpty() || to.isEmpty()) return ActionReceipt.failure("replace_region block id is invalid");
        int rx = clamp(integer(action, "radius_x", 4), 0, 8);
        int ry = clamp(integer(action, "radius_y", 2), 0, 8);
        int rz = clamp(integer(action, "radius_z", 4), 0, 8);
        int max = clamp(integer(action, "max_changes", 64), 1, 128);
        BlockPos center = actionPosition(level, actor, action);
        if (center == null) center = actor.blockPosition();
        List<BlockPos> positions = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-rx, -ry, -rz), center.offset(rx, ry, rz))) {
            if (positions.size() >= max) break;
            String path = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
            if (level.getBlockState(pos).is(from.get())
                    && (bool(action, "allow_village_infrastructure", false)
                    || PROTECTED.stream().noneMatch(path::contains))) positions.add(pos.immutable());
        }
        if (positions.isEmpty()) return ActionReceipt.failure("replace_region found no matching blocks");
        if (!consumeBudget(level, positions.size())) return ActionReceipt.failure("replace_region exceeds mutation budget");
        positions.forEach(pos -> level.setBlockAndUpdate(pos, to.get().defaultBlockState()));
        return ActionReceipt.changed("replaced " + positions.size() + " block(s)");
    }

    private ActionReceipt breakBlock(ServerLevel level, Entity actor, JsonObject action) {
        BlockPos pos = actionPosition(level, actor, action);
        if (pos == null) return ActionReceipt.failure("invalid break position");
        BlockState state = level.getBlockState(pos);
        String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        if (state.isAir() || state.getDestroySpeed(level, pos) < 0 || level.getBlockEntity(pos) != null) {
            return ActionReceipt.failure("break target is air, unbreakable, or block entity");
        }
        if (!bool(action, "allow_village_infrastructure", false)
                && PROTECTED.stream().anyMatch(path::contains)) {
            return ActionReceipt.failure("protected village infrastructure break rejected");
        }
        return level.destroyBlock(pos, true, actor, 512)
                ? ActionReceipt.changed("broke block with drops at " + pos.toShortString())
                : ActionReceipt.failure("world rejected break_block");
    }

    private ActionReceipt spawnEntity(ServerLevel level, Entity actor, JsonObject action) {
        Identifier id = Identifier.tryParse(string(action, "entity", ""));
        Optional<EntityType<?>> type = id == null ? Optional.empty() : BuiltInRegistries.ENTITY_TYPE.getOptional(id);
        if (type.isEmpty() || id.getPath().equals("player") || id.getPath().equals("ender_dragon")
                || id.getPath().equals("wither")) return ActionReceipt.failure("unsafe or unknown entity type");
        BlockPos pos = actionPosition(level, actor, action);
        if (pos == null) return ActionReceipt.failure("invalid spawn position");
        int count = clamp(integer(action, "count", 1), 1, 4);
        int spawned = 0;
        for (int index = 0; index < count; index++) {
            if (type.get().spawn(level, pos, EntitySpawnReason.TRIGGERED) != null) spawned++;
        }
        return spawned > 0 ? ActionReceipt.changed("spawned " + spawned + " entity(s)")
                : ActionReceipt.failure("entity spawn failed");
    }

    private ActionReceipt broadcast(ServerLevel level, Entity actor, WorldPatchDefinition patch, JsonObject action) {
        String message = truncate(string(action, "message", ""), 256);
        if (message.isBlank()) return ActionReceipt.failure("broadcast message is empty");
        double radius = clamp(number(action, "radius", 32.0), 1.0, 64.0);
        Component component = Component.literal("[WorldPatch/" + patch.id() + "] " + message);
        for (Player player : level.players()) {
            if (player.distanceToSqr(actor) <= radius * radius) player.sendSystemMessage(component);
        }
        return ActionReceipt.success("broadcast delivered");
    }

    private ActionReceipt giveProgrammableItem(ServerLevel level, Entity actor,
                                                WorldPatchDefinition patch, JsonObject action) {
        if (!(actor instanceof Villager villager)) return ActionReceipt.failure("programmable item actor is not an Agent");
        ItemStack stack = ProgrammableItem.createStack(patch.id(), string(action, "name", patch.id()),
                string(action, "description", patch.goal()));
        ItemStack held = villager.getItemBySlot(EquipmentSlot.MAINHAND);
        if (!held.isEmpty() && !ProgrammableItem.patchId(held).equals(patch.id())) {
            villager.spawnAtLocation(level, held.copy());
        }
        villager.setItemSlot(EquipmentSlot.MAINHAND, stack);
        villager.setGuaranteedDrop(EquipmentSlot.MAINHAND);
        return ActionReceipt.changed("created programmable carrier for " + patch.id());
    }

    private ActionReceipt emitEvent(ServerLevel level, Entity actor, JsonObject action) {
        String event = truncate(string(action, "event", ""), 64);
        if (event.isBlank()) return ActionReceipt.failure("custom event is empty");
        fire(level, actor, "custom_event", null, event);
        return ActionReceipt.changed("emitted custom event " + event);
    }

    private synchronized ActionReceipt scheduleEvent(ServerLevel level, Entity actor,
                                                      WorldPatchDefinition patch, JsonObject action) {
        String event = truncate(string(action, "event", ""), 64);
        if (event.isBlank() || scheduled.size() >= 256) return ActionReceipt.failure("scheduled event rejected");
        long delay = clamp(integer(action, "delay", 20), 1, 72_000);
        scheduled.addLast(new ScheduledEvent(level.getGameTime() + delay, actor.getUUID(), event, patch.id()));
        return ActionReceipt.changed("scheduled " + event + " after " + delay + " ticks");
    }

    private synchronized ActionReceipt setVariable(String patchId, JsonObject action, boolean add) {
        String key = string(action, "key", "");
        if (!key.matches("[a-z0-9_.-]{1,64}")) return ActionReceipt.failure("invalid variable key");
        double value = number(action, "value", add ? 1.0 : 0.0);
        Map<String, Double> patchVariables = variables.computeIfAbsent(patchId, ignored -> new LinkedHashMap<>());
        patchVariables.put(key, add ? patchVariables.getOrDefault(key, 0.0) + value : value);
        return ActionReceipt.changed((add ? "added variable " : "set variable ") + key + "=" + patchVariables.get(key));
    }

    private ActionReceipt giveItem(ServerLevel level, Entity actor, JsonObject action) {
        Identifier id = Identifier.tryParse(string(action, "item", ""));
        Optional<Item> item = id == null ? Optional.empty() : BuiltInRegistries.ITEM.getOptional(id);
        if (item.isEmpty()) return ActionReceipt.failure("unknown item id");
        List<LivingEntity> targets = targets(level, actor, action);
        if (targets.isEmpty()) return ActionReceipt.failure("give_item has no targets");
        int count = clamp(integer(action, "count", 1), 1, 16);
        for (LivingEntity target : targets) {
            ItemStack stack = new ItemStack(item.get(), count);
            if (target instanceof Villager villager) {
                ItemStack remainder = villager.getInventory().addItem(stack);
                if (!remainder.isEmpty()) villager.spawnAtLocation(level, remainder);
            } else target.spawnAtLocation(level, stack);
        }
        return ActionReceipt.changed("gave item to " + targets.size() + " target(s)");
    }

    private ActionReceipt damage(ServerLevel level, Entity actor, JsonObject action) {
        List<LivingEntity> targets = targets(level, actor, action);
        if (targets.isEmpty()) return ActionReceipt.failure("damage_entities has no hostile targets");
        float amount = (float) clamp(number(action, "amount", 4.0), 0.5, 20.0);
        var source = actor instanceof LivingEntity living
                ? level.damageSources().mobAttack(living) : level.damageSources().magic();
        int damaged = 0;
        for (LivingEntity target : targets) if (target.hurtServer(level, source, amount)) damaged++;
        return damaged > 0 ? ActionReceipt.changed("damaged " + damaged + " hostile(s)")
                : ActionReceipt.failure("hostiles rejected damage");
    }

    private ActionReceipt repel(ServerLevel level, Entity actor, JsonObject action) {
        List<LivingEntity> targets = targets(level, actor, action);
        if (targets.isEmpty()) return ActionReceipt.failure("repel_entities has no targets");
        double strength = clamp(number(action, "strength", 1.25), 0.1, 3.0);
        double vertical = clamp(number(action, "vertical", 0.35), 0.0, 1.5);
        for (LivingEntity target : targets) {
            Vec3 away = target.position().subtract(actor.position());
            if (away.horizontalDistanceSqr() < 0.001) away = new Vec3(1.0, 0.0, 0.0);
            Vec3 push = new Vec3(away.x, 0.0, away.z).normalize().scale(strength);
            target.push(push.x, vertical, push.z);
        }
        return ActionReceipt.changed("repelled " + targets.size() + " entity(s)");
    }

    private ActionReceipt teleport(ServerLevel level, Entity actor, JsonObject action) {
        List<LivingEntity> targets = targets(level, actor, action);
        if (targets.isEmpty()) return ActionReceipt.failure("teleport_entities has no targets");
        int moved = 0;
        for (LivingEntity target : targets) {
            BlockPos destination = bool(action, "relative", true)
                    ? target.blockPosition().offset(clamp(integer(action, "x", 0), -16, 16),
                    clamp(integer(action, "y", 0), -16, 16), clamp(integer(action, "z", 0), -16, 16))
                    : actionPosition(level, actor, action);
            if (destination == null) continue;
            if (bool(action, "surface_anchor", false)) {
                destination = new BlockPos(destination.getX(), level.getHeight(
                        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, destination.getX(), destination.getZ()), destination.getZ());
            }
            if (!level.getBlockState(destination).canBeReplaced()
                    || !level.getBlockState(destination.above()).canBeReplaced()) continue;
            target.teleportTo(destination.getX() + 0.5, destination.getY(), destination.getZ() + 0.5);
            moved++;
        }
        return moved > 0 ? ActionReceipt.changed("teleported " + moved + " entity(s)")
                : ActionReceipt.failure("no safe teleport destination");
    }

    private ActionReceipt lightning(ServerLevel level, Entity actor, JsonObject action) {
        List<LivingEntity> targets = targets(level, actor, action);
        boolean changed = MinecraftMechanicsPolicy.executeSafeLightning(level, actor, targets,
                clamp(integer(action, "count", 1), 1, 4),
                (float) clamp(number(action, "amount", 8.0), 1.0, 20.0));
        return changed ? ActionReceipt.changed("safe visual lightning affected hostiles")
                : ActionReceipt.failure("safe lightning has no hostile targets");
    }

    private ActionReceipt weather(ServerLevel level, JsonObject action) {
        String mode = string(action, "weather", "clear");
        int duration = clamp(integer(action, "duration", 6000), 200, 24_000);
        var data = level.getWeatherData();
        if ("rain".equals(mode)) {
            data.setClearWeatherTime(0);
            data.setRaining(true);
            data.setRainTime(duration);
        } else {
            data.setClearWeatherTime(duration);
            data.setRaining(false);
            data.setRainTime(0);
        }
        data.setThundering(false);
        data.setThunderTime(0);
        return ActionReceipt.changed("weather set to " + mode + " without thunder");
    }

    private boolean conditionsPass(ServerLevel level, Entity actor, WorldPatchDefinition patch) {
        for (JsonObject condition : patch.conditions()) {
            String type = string(condition, "type", "");
            switch (type) {
                case "health_below" -> {
                    if (!(actor instanceof LivingEntity living)
                            || living.getHealth() >= number(condition, "value", living.getMaxHealth())) return false;
                }
                case "hostile_nearby" -> {
                    if (targets(level, actor, hostileTarget(condition)).isEmpty()) return false;
                }
                case "entity_count" -> {
                    int actual = targets(level, actor, condition).size();
                    if (!compare(actual, number(condition, "value", 1), string(condition, "operator", "gte"))) return false;
                }
                case "time_between" -> {
                    long time = Math.floorMod(level.getOverworldClockTime(), 24_000L);
                    long min = clamp(integer(condition, "min_time", 0), 0, 23_999);
                    long max = clamp(integer(condition, "max_time", 23_999), 0, 23_999);
                    if (!(min <= max ? time >= min && time <= max : time >= min || time <= max)) return false;
                }
                case "variable_compare" -> {
                    String key = string(condition, "key", "");
                    double actual = variable(patch.id(), key);
                    double expected = condition.has("value_key")
                            ? variable(patch.id(), string(condition, "value_key", ""))
                            : number(condition, "value", 0.0);
                    if (!compare(actual, expected, string(condition, "operator", "gte"))) return false;
                }
                case "random_chance" -> {
                    if (level.getRandom().nextDouble() >= clamp(number(condition, "value", 0.5), 0.0, 1.0)) return false;
                }
                case "goal_equals" -> {
                    if (!patch.goal().equalsIgnoreCase(string(condition, "value", ""))) return false;
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    private List<LivingEntity> targets(ServerLevel level, Entity actor, JsonObject action) {
        String target = string(action, "target", "self");
        double radius = clamp(number(action, "radius", 8.0), 1.0, 32.0);
        AABB area = actor.getBoundingBox().inflate(radius);
        return switch (target) {
            case "nearby_villagers" -> level.getEntitiesOfClass(Villager.class, area, Entity::isAlive)
                    .stream().map(entity -> (LivingEntity) entity).limit(32).toList();
            case "nearby_agents" -> level.getEntitiesOfClass(Villager.class, area,
                            entity -> entity.isAlive() && VillagerMindState.get(entity.getUUID()) != null)
                    .stream().map(entity -> (LivingEntity) entity).limit(32).toList();
            case "nearby_hostiles" -> level.getEntitiesOfClass(LivingEntity.class, area,
                            entity -> entity.isAlive() && (entity instanceof Enemy
                                    || actor instanceof Villager villager && AgentRuntime.isThreat(villager, entity)))
                    .stream().limit(32).toList();
            default -> actor instanceof LivingEntity living ? List.of(living) : List.of();
        };
    }

    private static JsonObject hostileTarget(JsonObject source) {
        JsonObject copy = source.deepCopy();
        copy.addProperty("target", "nearby_hostiles");
        return copy;
    }

    private boolean triggerMatches(ServerLevel level, WorldPatchDefinition patch,
                                   String type, String customEvent) {
        for (WorldPatchDefinition.Trigger trigger : patch.triggers()) {
            if (!type.equals(trigger.type())) continue;
            if ("custom_event".equals(type) && !stringEquals(trigger.event(), customEvent)) continue;
            if (!"server_tick".equals(type)) return true;
            if (level.getGameTime() % clamp(trigger.interval(), 20, 72_000) == 0L) return true;
        }
        return false;
    }

    private static boolean actionMatches(JsonObject action, String trigger) {
        JsonElement when = action.get("when");
        if (when == null || when.isJsonNull()) return true;
        if (!when.isJsonArray()) return false;
        for (JsonElement value : when.getAsJsonArray()) {
            if (value.isJsonPrimitive() && trigger.equals(value.getAsString())) return true;
        }
        return false;
    }

    private static boolean actionScopeContains(JsonObject action, String trigger) {
        JsonElement when = action.get("when");
        if (when == null || when.isJsonNull() || !when.isJsonArray()) return false;
        for (JsonElement value : when.getAsJsonArray()) {
            if (value.isJsonPrimitive() && trigger.equals(value.getAsString())) return true;
        }
        return false;
    }

    private Validation validate(WorldPatchDefinition patch) {
        if (patch == null) return Validation.failure("WorldPatch document is missing");
        if (patch.schemaVersion() != 2) return Validation.failure("schema_version must be 2");
        if (!ID.matcher(patch.id()).matches()) return Validation.failure("invalid WorldPatch id");
        if (patch.goal().isBlank() || patch.goal().length() > 320) return Validation.failure("goal is missing or too long");
        if (patch.triggers().isEmpty() || patch.triggers().size() > 8) return Validation.failure("triggers must contain 1-8 entries");
        if (patch.conditions().size() > 16) return Validation.failure("conditions exceed 16");
        if (patch.actions().isEmpty() || patch.actions().size() > MAX_ACTIONS) return Validation.failure("actions must contain 1-16 entries");
        Set<String> triggerTypes = new HashSet<>();
        for (WorldPatchDefinition.Trigger trigger : patch.triggers()) {
            if (trigger == null || !TRIGGERS.contains(trigger.type())) return Validation.failure("unsupported trigger");
            if ("server_tick".equals(trigger.type()) && (trigger.interval() < 20 || trigger.interval() > 72_000)) {
                return Validation.failure("server_tick interval must be 20-72000");
            }
            if ("custom_event".equals(trigger.type()) && (trigger.event() == null || trigger.event().isBlank())) {
                return Validation.failure("custom_event requires event");
            }
            triggerTypes.add(trigger.type());
        }
        for (JsonObject condition : patch.conditions()) {
            if (condition == null || !CONDITIONS.contains(string(condition, "type", ""))) {
                return Validation.failure("unsupported condition");
            }
        }
        boolean multiTrigger = triggerTypes.size() > 1;
        for (JsonObject action : patch.actions()) {
            String type = string(action, "type", "");
            if (!ACTIONS.contains(type)) return Validation.failure("unsupported action " + type);
            String mechanics = MinecraftMechanicsPolicy.validateAction(action);
            if (!mechanics.isBlank()) return Validation.failure(mechanics);
            if (multiTrigger && !action.has("when")) {
                return Validation.failure("every action in a multi-trigger patch requires when:[...]");
            }
            if (action.has("when")) {
                if (!action.get("when").isJsonArray()) return Validation.failure("action.when must be an array");
                for (JsonElement value : action.getAsJsonArray("when")) {
                    if (!value.isJsonPrimitive() || !triggerTypes.contains(value.getAsString())) {
                        return Validation.failure("action.when references an undeclared trigger");
                    }
                }
            }
            boolean runsOnInstall = actionScopeContains(action, "patch_installed")
                    || !action.has("when") && triggerTypes.contains("patch_installed");
            if (runsOnInstall && MUTATIONS.contains(type)) {
                return Validation.failure("patch_installed is registration-only; mutations require invoke, item use or events");
            }
            if ("set_blocks".equals(type)) {
                JsonArray blocks = action.has("blocks") && action.get("blocks").isJsonArray()
                        ? action.getAsJsonArray("blocks") : null;
                if (blocks == null || blocks.isEmpty() || blocks.size() > 128) {
                    return Validation.failure("set_blocks requires 1-128 entries");
                }
            }
        }
        return Validation.ok();
    }

    private static WorldPatchDefinition normalize(WorldPatchDefinition source) {
        if (source == null) return new WorldPatchDefinition(0, "", "", false, List.of(), List.of(), List.of());
        return new WorldPatchDefinition(source.schemaVersion(), source.id() == null ? "" : source.id().strip(),
                source.goal() == null ? "" : source.goal().strip(), source.enabled(),
                source.triggers() == null ? List.of() : source.triggers().stream().filter(java.util.Objects::nonNull).toList(),
                source.conditions() == null ? List.of() : source.conditions().stream().filter(java.util.Objects::nonNull)
                        .map(JsonObject::deepCopy).toList(),
                source.actions() == null ? List.of() : source.actions().stream().filter(java.util.Objects::nonNull)
                        .map(JsonObject::deepCopy).toList());
    }

    private BlockPos actionPosition(ServerLevel level, Entity actor, JsonObject action) {
        int x = integer(action, "x", 0);
        int y = integer(action, "y", 0);
        int z = integer(action, "z", 0);
        boolean relative = bool(action, "relative", true);
        BlockPos pos = relative ? actor.blockPosition().offset(clamp(x, -32, 32), clamp(y, -16, 16), clamp(z, -32, 32))
                : new BlockPos(x, y, z);
        if (!relative && actor.blockPosition().distSqr(pos) > 32.0 * 32.0) return null;
        if (!level.getWorldBorder().isWithinBounds(pos)) return null;
        return pos;
    }

    private static BlockState blockState(JsonObject action) {
        Identifier id = Identifier.tryParse(string(action, "block", ""));
        return id == null ? null : BuiltInRegistries.BLOCK.getOptional(id)
                .map(Block::defaultBlockState).orElse(null);
    }

    private synchronized int recordFailure(ServerLevel level, WorldPatchDefinition patch,
                                           String trigger, String evidence) {
        String key = failureKey(level, patch.id(), trigger);
        int count = failures.merge(key, 1, Integer::sum);
        if (count < 3 || !patch.enabled()) return count;
        WorldPatchDefinition disabled = new WorldPatchDefinition(patch.schemaVersion(), patch.id(), patch.goal(), false,
                patch.triggers(), patch.conditions(), patch.actions());
        patches.put(patch.id(), disabled);
        try {
            persist();
        } catch (IOException exception) {
            VillagerMind.LOGGER.error("Failed to persist quarantine for {}", patch.id(), exception);
        }
        if (quarantineAnnounced.add(patch.id())) {
            Component message = Component.literal("[WorldPatch/" + patch.id()
                    + "] 连续执行失败 3 次，已隔离。失败原因：" + truncate(evidence, 180));
            for (Player player : level.players()) player.sendSystemMessage(message);
        }
        addAudit(patch.id(), "quarantine", evidence);
        return count;
    }

    private synchronized void resetFailure(ServerLevel level, String patchId, String trigger) {
        failures.remove(failureKey(level, patchId, trigger));
    }

    private synchronized void clearRuntimeState(String patchId) {
        failures.keySet().removeIf(key -> key.contains("\u0000" + patchId + "\u0000"));
        variables.remove(patchId);
        quarantineAnnounced.remove(patchId);
        scheduled.removeIf(event -> patchId.equals(event.patchId));
    }

    private synchronized boolean consumeBudget(ServerLevel level, int amount) {
        String dimension = level.dimension().identifier().toString();
        long tick = level.getGameTime();
        MutationBudget current = budgets.get(dimension);
        int used = current == null || current.tick != tick ? 0 : current.used;
        if (amount < 0 || used + amount > MAX_MUTATIONS_PER_TICK) return false;
        budgets.put(dimension, new MutationBudget(tick, used + amount));
        return true;
    }

    private void processScheduled(MinecraftServer server) {
        List<ScheduledEvent> due = new ArrayList<>();
        synchronized (this) {
            long now = server.overworld().getGameTime();
            scheduled.removeIf(event -> {
                if (event.dueTick > now) return false;
                due.add(event);
                return true;
            });
        }
        for (ScheduledEvent event : due) {
            for (ServerLevel level : server.getAllLevels()) {
                Entity actor = level.getEntity(event.actorId);
                if (actor != null) {
                    fire(level, actor, "custom_event", event.patchId, event.event);
                    break;
                }
            }
        }
    }

    private synchronized double variable(String patchId, String key) {
        return variables.getOrDefault(patchId, Map.of()).getOrDefault(key, 0.0);
    }

    private synchronized List<WorldPatchDefinition> snapshot() {
        return new ArrayList<>(patches.values());
    }

    private synchronized void persist() throws IOException {
        if (store == null) throw new IOException("WorldPatch store is detached");
        store.save(patches);
    }

    private synchronized void addAudit(String patchId, String event, String result) {
        if (audit.size() >= 512) audit.removeFirst();
        audit.addLast(new AuditEntry(Instant.now().toString(), patchId, event, truncate(result, 512)));
    }

    private static Entity publicActor(ServerLevel level) {
        for (Map.Entry<UUID, VillagerMindState.Binding> entry : VillagerMindState.bindings()) {
            Entity entity = level.getEntity(entry.getKey());
            if (entity instanceof Villager villager && villager.isAlive()) return villager;
        }
        return level.players().stream().findFirst().orElse(null);
    }

    private static boolean compare(double actual, double expected, String operator) {
        return switch (operator) {
            case "eq" -> Double.compare(actual, expected) == 0;
            case "neq" -> Double.compare(actual, expected) != 0;
            case "gt" -> actual > expected;
            case "lt" -> actual < expected;
            case "lte" -> actual <= expected;
            default -> actual >= expected;
        };
    }

    private static String failureKey(ServerLevel level, String patchId, String trigger) {
        return level.dimension().identifier() + "\u0000" + patchId + "\u0000" + trigger;
    }

    private static boolean stringEquals(String left, String right) {
        return left == null ? right == null : left.equals(right);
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

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String truncate(String value, int max) {
        String safe = value == null ? "" : value.strip();
        return safe.length() <= max ? safe : safe.substring(0, max);
    }

    public record PatchResult(boolean success, String message, String normalizedJson) {
        public static PatchResult success(String message, String normalizedJson) {
            return new PatchResult(true, message, normalizedJson);
        }

        public static PatchResult failure(String message) {
            return new PatchResult(false, message, "");
        }
    }

    private record Validation(boolean success, String message) {
        static Validation ok() {
            return new Validation(true, "ok");
        }

        static Validation failure(String message) {
            return new Validation(false, message);
        }
    }

    private record ActionReceipt(boolean success, boolean changed, String evidence) {
        static ActionReceipt success(String evidence) {
            return new ActionReceipt(true, false, evidence);
        }

        static ActionReceipt changed(String evidence) {
            return new ActionReceipt(true, true, evidence);
        }

        static ActionReceipt failure(String evidence) {
            return new ActionReceipt(false, false, evidence);
        }
    }

    private record FireReport(int successfulActions, int worldChanges, int failedActions, String evidence) {
        static FireReport failure(String evidence) {
            return new FireReport(0, 0, 1, evidence);
        }
    }

    private record MutationBudget(long tick, int used) {
    }

    private record ScheduledEvent(long dueTick, UUID actorId, String event, String patchId) {
    }

    private record PlannedBlock(BlockPos pos, BlockState state, BlockState previous) {
    }

    private record AuditEntry(String at, String patchId, String event, String result) {
    }
}
