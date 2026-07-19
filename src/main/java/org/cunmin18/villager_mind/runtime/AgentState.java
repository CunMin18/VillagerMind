package org.cunmin18.villager_mind.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/** Single source of truth for one Agent. Subsystems append facts; only AgentRuntime changes ownership. */
final class AgentState {
    final UUID agentId;
    final Personality personality;
    final Deque<AgentEvent> events = new ArrayDeque<>();
    final Deque<PlayerMessage> playerInbox = new ArrayDeque<>();
    final Map<UUID, PlayerRelation> relations = new LinkedHashMap<>();
    final Set<String> observedBuildSites = new LinkedHashSet<>();
    final Map<String, BreakAuthorization> observedBreakTargets = new LinkedHashMap<>();
    AgentMission mission;
    ActionExecutor.Session action;
    EmergencyDirective emergency;
    boolean planning;
    boolean dialogueInFlight;
    long planningEpoch;
    long latestPublicSequence = -1L;
    long latestReplySequence = -1L;
    long nextDecisionTick;
    long nextDialogueTick;
    String lastOutcome = "none";
    String lastDecisionReason = "none";
    String lastAnnouncedStep = "";
    String lastEmergencyAnnouncement = "";
    long lastEmergencySpeechTick = -1_000L;

    AgentState(UUID agentId) {
        this.agentId = agentId;
        this.personality = Personality.from(agentId);
    }

    void addEvent(AgentEvent event) {
        events.removeIf(existing -> existing.key.equals(event.key));
        events.addLast(event);
        while (events.size() > 24) events.removeFirst();
    }

    void prune(long now) {
        events.removeIf(event -> event.expiresAt >= 0L && event.expiresAt < now);
        while (playerInbox.size() > 12) playerInbox.removeFirst();
    }

    AgentEvent highestEvent(long now) {
        prune(now);
        return events.stream().max((left, right) -> {
            int priority = Integer.compare(left.priority, right.priority);
            return priority != 0 ? priority : Long.compare(left.createdAt, right.createdAt);
        }).orElse(null);
    }

    JsonObject toJson(long now) {
        JsonObject root = new JsonObject();
        root.addProperty("agent_uuid", agentId.toString());
        root.add("personality_seed", personality.toJson());
        root.addProperty("last_outcome", lastOutcome);
        root.addProperty("last_decision_reason", lastDecisionReason);
        root.addProperty("planning", planning);
        root.addProperty("active_action", action == null ? "none" : action.kind().name().toLowerCase());
        root.add("mission", mission == null ? new JsonObject() : mission.toJson());
        JsonArray eventValues = new JsonArray();
        events.stream().sorted((left, right) -> Integer.compare(right.priority, left.priority)).limit(12)
                .forEach(event -> eventValues.add(event.toJson(now)));
        root.add("event_queue", eventValues);
        JsonArray inbox = new JsonArray();
        for (PlayerMessage message : playerInbox) inbox.add(message.toJson(now));
        root.add("player_messages", inbox);
        JsonArray relationValues = new JsonArray();
        relations.forEach((id, relation) -> relationValues.add(relation.toJson(id, now)));
        root.add("player_relations", relationValues);
        return root;
    }

    record AgentEvent(String key, EventType type, int priority, UUID sourceId, String evidence,
                      long createdAt, long expiresAt) {
        JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("type", type.name().toLowerCase());
            root.addProperty("priority", priority);
            root.addProperty("source_uuid", sourceId == null ? "" : sourceId.toString());
            root.addProperty("evidence", evidence);
            root.addProperty("ticks_ago", Math.max(0L, now - createdAt));
            root.addProperty("ticks_remaining", expiresAt < 0L ? -1L : Math.max(0L, expiresAt - now));
            return root;
        }
    }

    enum EventType {
        HAZARD,
        HOSTILE,
        ATTACKED,
        PLAYER_THREAT,
        PLAYER_SPEECH,
        COLLABORATION,
        ACTION_FAILURE,
        MISSION_COMPLETE
    }

    record PlayerMessage(long sequence, UUID playerId, String playerName, String message,
                         int affinityAfter, boolean addressed, long createdAt) {
        JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("sequence", sequence);
            root.addProperty("player_uuid", playerId.toString());
            root.addProperty("player_name", playerName);
            root.addProperty("message", message);
            root.addProperty("affinity_after", affinityAfter);
            root.addProperty("addressed_me", addressed);
            root.addProperty("ticks_ago", Math.max(0L, now - createdAt));
            return root;
        }
    }

    record BreakAuthorization(String blockId, BlockPos stand, boolean naturalTree, String structureRisk) {
    }

    record PlayerRelation(String playerName, int affinity, int attackStrikes, float accumulatedDamage,
                          long lastInteraction, long lastAttack, String lastMessage) {
        PlayerRelation withMessage(String name, int nextAffinity, long now, String message) {
            return new PlayerRelation(name, nextAffinity, attackStrikes, accumulatedDamage,
                    now, lastAttack, message);
        }

        PlayerRelation withAttack(String name, int strikes, float damage, int nextAffinity, long now) {
            return new PlayerRelation(name, nextAffinity, strikes, damage, now, now, lastMessage);
        }

        JsonObject toJson(UUID id, long now) {
            JsonObject root = new JsonObject();
            root.addProperty("player_uuid", id.toString());
            root.addProperty("player_name", playerName);
            root.addProperty("affinity", affinity);
            root.addProperty("attack_strikes", attackStrikes);
            root.addProperty("accumulated_damage", accumulatedDamage);
            root.addProperty("last_message", lastMessage);
            root.addProperty("ticks_since_interaction", Math.max(0L, now - lastInteraction));
            root.addProperty("ticks_since_attack", lastAttack < 0L ? -1L : Math.max(0L, now - lastAttack));
            return root;
        }
    }

    record EmergencyDirective(EmergencyType type, UUID targetId, String evidence, long createdAt) {
    }

    enum EmergencyType {
        FLEE,
        FIGHT,
        INTERCEPT,
        EXTINGUISH
    }

    /** Stable individuality seed. Experience, relationships and remembered speech provide the evolving part. */
    record Personality(String temperament, String socialStyle, String riskStyle,
                       String creativeDrive, String coreValue) {
        private static Personality from(UUID id) {
            long seed = id.getMostSignificantBits() ^ Long.rotateLeft(id.getLeastSignificantBits(), 17);
            return new Personality(
                    pick(seed, 3, "沉着而讲究证据", "精力旺盛而好奇", "克制、耐心但意志坚定", "敏锐而富有竞争心"),
                    pick(seed, 11, "说话温和，擅长把伙伴带进计划", "直率、有幽默感，不喜欢空话", "寡言但一开口就很具体", "热情外向，喜欢公开讨论想法"),
                    pick(seed, 23, "偏好先侦察再承担风险", "愿意为高价值成果大胆试验", "优先保护同伴，绝不做无意义冒险", "善于准备退路后快速行动"),
                    pick(seed, 37, "喜欢把零散资源组织成长期系统", "热衷创造前所未见但实用的世界规则", "擅长改造空间、交通和防御", "喜欢用协作项目扩大整个村庄的能力"),
                    pick(seed, 51, "知识与可验证的进步", "村民共同体的自由与尊严", "可靠的伙伴关系", "让世界持续变得更有趣、更宜居"));
        }

        private static String pick(long seed, int rotation, String... values) {
            long mixed = seed ^ Long.rotateLeft(seed, rotation);
            return values[(int) Math.floorMod(mixed, values.length)];
        }

        private JsonObject toJson() {
            JsonObject root = new JsonObject();
            root.addProperty("temperament", temperament);
            root.addProperty("social_style", socialStyle);
            root.addProperty("risk_style", riskStyle);
            root.addProperty("creative_drive", creativeDrive);
            root.addProperty("core_value", coreValue);
            root.addProperty("growth_rule",
                    "保持身份连续性，并根据行动结果、公共对话、合作经历和玩家关系逐渐形成更鲜明的观点");
            return root;
        }
    }
}
