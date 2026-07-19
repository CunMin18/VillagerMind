package org.cunmin18.villager_mind.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A complete objective submitted once by the planner and executed step-by-step by Minecraft. */
final class AgentMission {
    private static final Set<ActionType> WORLD_ACTIONS = Set.of(
            ActionType.MOVE, ActionType.LOOK, ActionType.BREAK_BLOCK, ActionType.PLACE_BLOCK,
            ActionType.PICKUP_ITEM, ActionType.CRAFT_ITEM, ActionType.USE_ITEM,
            ActionType.ATTACK_ENTITY, ActionType.INSTALL_PATCH,
            ActionType.INVOKE_PATCH, ActionType.DELEGATE, ActionType.REPORT, ActionType.WAIT,
            ActionType.OBSERVE, ActionType.SPEAK
    );

    private final String id;
    private final String objective;
    private final String rationale;
    private final String successCriteria;
    private final String announcement;
    private final String completionMessage;
    private final int priority;
    private final List<StepProgress> steps;
    private final long createdAt;
    private int cursor;
    private Status status = Status.ACTIVE;
    private String blocker = "";
    private String finalEvidence = "";

    private AgentMission(String id, String objective, String rationale, String successCriteria,
                         String announcement, String completionMessage, int priority,
                         List<StepProgress> steps, long createdAt) {
        this.id = id;
        this.objective = objective;
        this.rationale = rationale;
        this.successCriteria = successCriteria;
        this.announcement = announcement;
        this.completionMessage = completionMessage;
        this.priority = priority;
        this.steps = steps;
        this.createdAt = createdAt;
    }

    static ParseResult parse(JsonObject document, long now) {
        if (document == null) return ParseResult.failure("mission document is missing");
        String id = safeIdentifier(string(document, "mission_id", ""), "mission_" + now, 64);
        String objective = string(document, "objective", "").strip();
        String rationale = string(document, "rationale", "").strip();
        String success = string(document, "success_criteria", "").strip();
        String announcement = string(document, "announcement", "").strip();
        String completionMessage = string(document, "completion_message", "").strip();
        int priority = clamp(integer(document, "priority", 50), 1, 100);
        JsonArray source = array(document, "steps");
        if (!concrete(objective, 4) || !concrete(rationale, 4) || !concrete(success, 4)) {
            return ParseResult.failure("objective, rationale and success_criteria must be concrete");
        }
        if (source == null || source.isEmpty() || source.size() > 8) {
            return ParseResult.failure("mission requires 1-8 ordered steps");
        }
        List<StepProgress> steps = new ArrayList<>();
        int stepIndex = 0;
        for (JsonElement element : source) {
            if (!element.isJsonObject()) return ParseResult.failure("every mission step must be an object");
            JsonObject value = element.getAsJsonObject();
            String stepId = safeIdentifier(string(value, "id", ""), "step_" + (++stepIndex), 48);
            String actionName = string(value, "action", "").strip().toUpperCase(Locale.ROOT);
            String purpose = string(value, "purpose", "").strip();
            String expected = string(value, "expected_evidence", "").strip();
            String publicMessage = string(value, "public_message", "").strip();
            ActionType action;
            try {
                action = ActionType.valueOf(actionName);
            } catch (IllegalArgumentException exception) {
                return ParseResult.failure("unsupported action " + actionName);
            }
            if (!WORLD_ACTIONS.contains(action) || !concrete(purpose, 4) || !concrete(expected, 4)) {
                return ParseResult.failure("invalid step id, action, purpose or expected_evidence");
            }
            if (steps.stream().anyMatch(step -> step.definition.id.equals(stepId))) {
                return ParseResult.failure("duplicate step id " + stepId);
            }
            JsonObject arguments = value.has("arguments") && value.get("arguments").isJsonObject()
                    ? value.getAsJsonObject("arguments").deepCopy() : new JsonObject();
            String argumentError = validateArguments(action, purpose, expected, arguments);
            if (!argumentError.isBlank()) return ParseResult.failure("step " + stepId + ": " + argumentError);
            steps.add(new StepProgress(new Step(stepId, action, purpose, expected, publicMessage, arguments)));
        }
        boolean hasDeliverable = steps.stream().map(step -> step.definition.action).anyMatch(action -> Set.of(
                ActionType.BREAK_BLOCK, ActionType.PLACE_BLOCK, ActionType.PICKUP_ITEM,
                ActionType.CRAFT_ITEM, ActionType.USE_ITEM, ActionType.ATTACK_ENTITY,
                ActionType.INSTALL_PATCH, ActionType.INVOKE_PATCH,
                ActionType.DELEGATE, ActionType.REPORT, ActionType.OBSERVE).contains(action));
        if (!hasDeliverable) {
            return ParseResult.failure("strategic mission has no deliverable; movement, waiting and speech alone are not progress");
        }
        boolean hasEmbodiedOrWorldProgress = steps.stream().map(step -> step.definition.action).anyMatch(action -> Set.of(
                ActionType.MOVE, ActionType.BREAK_BLOCK, ActionType.PLACE_BLOCK, ActionType.PICKUP_ITEM,
                ActionType.CRAFT_ITEM, ActionType.USE_ITEM, ActionType.ATTACK_ENTITY,
                ActionType.INSTALL_PATCH, ActionType.INVOKE_PATCH, ActionType.DELEGATE).contains(action));
        boolean onlyInformationalDeliverable = steps.stream().map(step -> step.definition.action)
                .anyMatch(action -> action == ActionType.OBSERVE || action == ActionType.REPORT);
        if (onlyInformationalDeliverable && !hasEmbodiedOrWorldProgress) {
            return ParseResult.failure("observe/report-only mission rejected: scouting must MOVE to a verified exploration site first");
        }
        if (announcement.isBlank()) announcement = "我先来处理这件事：“ + objective + ”。";
        if (completionMessage.isBlank()) completionMessage = "这件事已经办妥了：“ + objective + ”。";
        return ParseResult.success(new AgentMission(id, objective, rationale, success,
                announcement, completionMessage, priority, steps, now));
    }

    Step currentStep() {
        return cursor >= 0 && cursor < steps.size() ? steps.get(cursor).definition : null;
    }

    StepProgress currentProgress() {
        return cursor >= 0 && cursor < steps.size() ? steps.get(cursor) : null;
    }

    void startCurrent(long now) {
        StepProgress progress = currentProgress();
        if (progress == null || status != Status.ACTIVE) return;
        progress.status = StepStatus.RUNNING;
        progress.attempts++;
        progress.startedAt = now;
    }

    void succeedCurrent(String evidence, long now) {
        StepProgress progress = currentProgress();
        if (progress == null || status != Status.ACTIVE) return;
        progress.status = StepStatus.SUCCEEDED;
        progress.evidence = truncate(evidence, 512);
        progress.finishedAt = now;
        progress.consecutiveFailures = 0;
        cursor++;
        if (cursor >= steps.size()) {
            status = Status.COMPLETED;
            finalEvidence = progress.evidence;
        }
    }

    void failCurrent(String evidence, long now) {
        StepProgress progress = currentProgress();
        if (progress == null || status != Status.ACTIVE) return;
        progress.status = StepStatus.FAILED;
        progress.evidence = truncate(evidence, 512);
        progress.finishedAt = now;
        progress.consecutiveFailures++;
        status = Status.BLOCKED;
        blocker = "step " + progress.definition.id + " failed; fresh perception and replanning required: "
                + progress.evidence;
    }

    void resumeCurrent() {
        StepProgress progress = currentProgress();
        if (progress != null && status == Status.ACTIVE) progress.status = StepStatus.PENDING;
    }

    String id() {
        return id;
    }

    String objective() {
        return objective;
    }

    String rationale() {
        return rationale;
    }

    String topic() {
        String text = (objective + " " + rationale).toLowerCase(Locale.ROOT);
        if (containsAny(text, "bed", "sleep", "床", "睡眠", "繁殖", "生育")) return "sleep_capacity";
        if (containsAny(text, "health", "heal", "food", "bread", "健康", "治疗", "回血", "食物")) return "survival";
        if (containsAny(text, "zombie", "hostile", "defen", "僵尸", "敌人", "防御", "袭击")) return "defense";
        if (containsAny(text, "house", "shelter", "住房", "房子", "住所", "建筑")) return "housing";
        if (containsAny(text, "farm", "crop", "农田", "作物", "农业")) return "food_system";
        if (containsAny(text, "road", "bridge", "transport", "道路", "桥", "交通")) return "transport";
        if (containsAny(text, "explor", "survey", "探索", "侦察", "调查")) return "exploration";
        if (containsAny(text, "patch", "机制", "规则", "系统")) return "world_programming";
        if (containsAction(ActionType.DELEGATE) || containsAction(ActionType.REPORT)) return "collaboration";
        return "general_improvement";
    }

    String announcement() {
        return announcement;
    }

    String completionMessage() {
        return completionMessage;
    }

    int priority() {
        return priority;
    }

    Status status() {
        return status;
    }

    boolean isDone() {
        return status == Status.COMPLETED;
    }

    boolean needsRevision() {
        return status == Status.BLOCKED;
    }

    boolean containsAction(ActionType action) {
        return steps.stream().anyMatch(step -> step.definition.action == action);
    }

    String placementSiteError(java.util.Set<String> observedSites) {
        for (StepProgress progress : steps) {
            if (progress.definition.action != ActionType.PLACE_BLOCK) continue;
            JsonObject args = progress.definition.arguments;
            String key = integer(args, "x", 0) + "," + integer(args, "y", 0) + "," + integer(args, "z", 0);
            if (!observedSites.contains(key)) {
                return "place_block target " + key + " was not in the runtime-verified reachable build sites";
            }
        }
        return "";
    }

    String breakTargetError(Map<String, AgentState.BreakAuthorization> observedTargets) {
        for (StepProgress progress : steps) {
            if (progress.definition.action != ActionType.BREAK_BLOCK) continue;
            JsonObject args = progress.definition.arguments;
            String key = integer(args, "x", 0) + "," + integer(args, "y", 0) + "," + integer(args, "z", 0);
            AgentState.BreakAuthorization authorization = observedTargets.get(key);
            if (authorization == null) {
                return "break_block target " + key + " was not in runtime_verified_break_targets";
            }
            String expected = string(args, "expected_block", "");
            if (!authorization.blockId().equals(expected)) {
                return "break_block expected_block does not match the verified target at " + key;
            }
        }
        return "";
    }

    String liveBreakTargetError(ServerLevel level, Villager villager) {
        for (StepProgress progress : steps) {
            if (progress.definition.action != ActionType.BREAK_BLOCK) continue;
            JsonObject args = progress.definition.arguments;
            BlockPos target = new BlockPos(integer(args, "x", 0), integer(args, "y", 0), integer(args, "z", 0));
            String expected = string(args, "expected_block", "");
            String current = BuiltInRegistries.BLOCK.getKey(level.getBlockState(target).getBlock()).toString();
            if (!expected.equals(current)) {
                return "break_block target " + BreakTargetPolicy.key(target) + " changed since perception: expected "
                        + expected + " but live world contains " + current;
            }
            BreakTargetPolicy.Assessment assessment = BreakTargetPolicy.assess(level, villager, target, true);
            if (!assessment.allowed()) {
                return "break_block target " + BreakTargetPolicy.key(target)
                        + " failed live commit validation: " + assessment.reason();
            }
        }
        return "";
    }

    JsonObject toJson() {
        JsonObject root = new JsonObject();
        root.addProperty("mission_id", id);
        root.addProperty("objective", objective);
        root.addProperty("rationale", rationale);
        root.addProperty("success_criteria", successCriteria);
        root.addProperty("announcement", announcement);
        root.addProperty("completion_message", completionMessage);
        root.addProperty("priority", priority);
        root.addProperty("status", status.serialized());
        root.addProperty("current_step", cursor);
        root.addProperty("blocker", blocker);
        root.addProperty("final_evidence", finalEvidence);
        root.addProperty("created_at_tick", createdAt);
        JsonArray values = new JsonArray();
        for (StepProgress progress : steps) values.add(progress.toJson());
        root.add("steps", values);
        return root;
    }

    enum ActionType {
        MOVE,
        LOOK,
        BREAK_BLOCK,
        PLACE_BLOCK,
        PICKUP_ITEM,
        CRAFT_ITEM,
        USE_ITEM,
        ATTACK_ENTITY,
        INSTALL_PATCH,
        INVOKE_PATCH,
        DELEGATE,
        REPORT,
        WAIT,
        OBSERVE,
        SPEAK
    }

    enum Status {
        ACTIVE,
        BLOCKED,
        COMPLETED;

        String serialized() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private enum StepStatus {
        PENDING,
        RUNNING,
        FAILED,
        SUCCEEDED
    }

    record Step(String id, ActionType action, String purpose, String expectedEvidence,
                String publicMessage, JsonObject arguments) {
    }

    private static final class StepProgress {
        private final Step definition;
        private StepStatus status = StepStatus.PENDING;
        private int attempts;
        private int consecutiveFailures;
        private String evidence = "";
        private long startedAt = -1L;
        private long finishedAt = -1L;

        private StepProgress(Step definition) {
            this.definition = definition;
        }

        private JsonObject toJson() {
            JsonObject root = new JsonObject();
            root.addProperty("id", definition.id);
            root.addProperty("action", definition.action.name().toLowerCase(Locale.ROOT));
            root.addProperty("purpose", definition.purpose);
            root.addProperty("expected_evidence", definition.expectedEvidence);
            root.addProperty("public_message", definition.publicMessage);
            root.add("arguments", definition.arguments.deepCopy());
            root.addProperty("status", status.name().toLowerCase(Locale.ROOT));
            root.addProperty("attempts", attempts);
            root.addProperty("consecutive_failures", consecutiveFailures);
            root.addProperty("evidence", evidence);
            root.addProperty("started_at_tick", startedAt);
            root.addProperty("finished_at_tick", finishedAt);
            return root;
        }
    }

    record ParseResult(boolean success, AgentMission mission, String error) {
        static ParseResult success(AgentMission mission) {
            return new ParseResult(true, mission, "");
        }

        static ParseResult failure(String error) {
            return new ParseResult(false, null, error);
        }
    }

    private static JsonArray array(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : null;
    }

    private static String string(JsonObject object, String key, String fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsString();
    }

    private static int integer(JsonObject object, String key, int fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsInt();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean concrete(String value, int minimumCodePoints) {
        if (value == null) return false;
        String compact = value.strip().replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", "");
        return compact.codePointCount(0, compact.length()) >= minimumCodePoints;
    }

    private static String validateArguments(ActionType action, String purpose, String expected, JsonObject args) {
        return switch (action) {
            case MOVE -> coordinates(args) ? "" : "move requires numeric x,y,z";
            case LOOK -> coordinates(args) ? "" : "look requires numeric x,y,z";
            case BREAK_BLOCK -> !coordinates(args) ? "break_block requires numeric x,y,z"
                    : !text(args, "expected_block") ? "break_block requires expected_block"
                    : !text(args, "material_need") && !bool(args, "construction_clearance")
                    ? "break_block requires a concrete material_need" : "";
            case PLACE_BLOCK -> coordinates(args) && text(args, "block") ? ""
                    : "place_block requires numeric x,y,z and block";
            case PICKUP_ITEM -> text(args, "item") && text(args, "need") ? ""
                    : "pickup_item requires exact item and concrete need";
            case CRAFT_ITEM -> text(args, "item") && number(args, "count") ? ""
                    : "craft_item requires item and numeric count";
            case USE_ITEM -> text(args, "item") && text(args, "need") ? ""
                    : "use_item requires exact inventory item and concrete need";
            case ATTACK_ENTITY -> text(args, "target_uuid") || text(args, "entity_type") ? ""
                    : "attack_entity requires an observed target_uuid or entity_type";
            case INSTALL_PATCH -> args.has("patch_json") ? "" : "install_patch requires patch_json";
            case INVOKE_PATCH -> text(args, "patch_id") ? "" : "invoke_patch requires patch_id";
            case DELEGATE -> text(args, "project_id") && text(args, "objective")
                    && text(args, "target_uuid") && text(args, "deliverable") ? ""
                    : "delegate requires project_id, objective, target_uuid and deliverable";
            case REPORT -> text(args, "project_id") && text(args, "status") && text(args, "evidence") ? ""
                    : "report requires project_id, status and factual evidence";
            case WAIT -> !number(args, "ticks") ? "wait requires numeric ticks"
                    : containsAny(purpose + " " + expected, "heal", "eat", "recover", "craft", "pickup",
                    "回血", "进食", "恢复生命", "治疗", "制作", "拾取", "获得")
                    ? "wait only proves elapsed time and cannot perform or verify another action" : "";
            case OBSERVE -> validateObservation(args);
            case SPEAK -> text(args, "message") ? ""
                    : "speak requires arguments.message; routine action announcements are automatic";
        };
    }

    private static boolean coordinates(JsonObject args) {
        return number(args, "x") && number(args, "y") && number(args, "z");
    }

    private static String validateObservation(JsonObject args) {
        if (!text(args, "subject")) return "observe requires subject";
        return switch (string(args, "subject", "")) {
            case "position" -> "";
            case "entity" -> text(args, "target_uuid") || text(args, "entity_type") ? ""
                    : "observe entity requires target_uuid or entity_type";
            case "item" -> text(args, "item") ? "" : "observe item requires exact item id";
            case "patch", "village" -> "";
            default -> "unsupported observe subject";
        };
    }

    private static boolean text(JsonObject args, String key) {
        JsonElement value = args.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && !value.getAsString().isBlank();
    }

    private static boolean number(JsonObject args, String key) {
        JsonElement value = args.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
    }

    private static boolean bool(JsonObject args, String key) {
        JsonElement value = args.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && value.getAsBoolean();
    }

    private static boolean containsAny(String value, String... needles) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT);
        for (String needle : needles) if (normalized.contains(needle.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    private static String truncate(String value, int max) {
        String safe = value == null ? "" : value.strip();
        return safe.length() <= max ? safe : safe.substring(0, max);
    }

    private static String safeIdentifier(String value, String fallback, int max) {
        String safe = value == null ? "" : value.strip().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_.-]+", "_")
                .replaceAll("_+", "_")
                .replaceAll("^[_.-]+|[_.-]+$", "");
        if (safe.isBlank()) safe = fallback;
        return safe.length() <= max ? safe : safe.substring(0, max);
    }
}
