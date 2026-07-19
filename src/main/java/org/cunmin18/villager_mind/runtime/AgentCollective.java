package org.cunmin18.villager_mind.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import org.cunmin18.villager_mind.data.VillagerMindState;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Public blackboard: collaboration has owners, deliverables and evidence instead of free-form chatter loops. */
final class AgentCollective {
    private static final Map<String, Project> PROJECTS = new LinkedHashMap<>();
    private static final Map<UUID, Deque<AgentMessage>> INBOXES = new LinkedHashMap<>();
    private static final Deque<PublicSpeech> PUBLIC_CHAT = new ArrayDeque<>();
    private static final Map<String, ThemeClaim> THEME_CLAIMS = new LinkedHashMap<>();

    private AgentCollective() {
    }

    static synchronized String delegate(ServerLevel level, Villager sender, String projectId, String objective,
                                        UUID targetId, String deliverable) {
        if (!projectId.matches("[a-z0-9_.-]{1,64}")) return "delegate failed: invalid project_id";
        if (objective.strip().codePointCount(0, objective.strip().length()) < 4
                || deliverable.strip().codePointCount(0, deliverable.strip().length()) < 4) {
            return "delegate failed: objective and deliverable must be concrete";
        }
        if (targetId.equals(sender.getUUID())) return "delegate failed: target must be another Agent";
        if (!(level.getEntity(targetId) instanceof Villager target)
                || VillagerMindState.get(targetId) == null || !target.isAlive()) {
            return "delegate failed: target Agent is unavailable in this dimension";
        }
        Project project = PROJECTS.computeIfAbsent(projectId,
                ignored -> new Project(projectId, objective, sender.getUUID(), new LinkedHashMap<>(), "active"));
        if (!project.objective.equals(objective)) return "delegate failed: project_id already has another objective";
        Assignment assignment = new Assignment(targetId, deliverable, "assigned", "", level.getGameTime());
        project.assignments.put(targetId, assignment);
        addInbox(targetId, new AgentMessage(sender.getUUID(), projectId, deliverable, level.getGameTime()));
        AgentRuntime.wake(targetId, "received project " + projectId + " deliverable: " + deliverable);
        AgentRuntime.speak(level, sender, target.getName().getString().replaceFirst("^\\[Agent]\\s*", "")
                + "，我们一起做“" + objective + "”。你来负责：" + deliverable);
        return "delegated project " + projectId + " to " + target.getName().getString();
    }

    static synchronized String report(ServerLevel level, Villager reporter, String projectId,
                                      String status, String evidence) {
        Project project = PROJECTS.get(projectId);
        if (project == null) {
            if (!projectId.matches("[a-z0-9_.-]{1,64}")) return "report failed: invalid project_id";
            project = new Project(projectId, "standalone Agent report: " + projectId,
                    reporter.getUUID(), new LinkedHashMap<>(), "active");
            PROJECTS.put(projectId, project);
        }
        Assignment old = project.assignments.get(reporter.getUUID());
        if (old == null && !project.owner.equals(reporter.getUUID())) {
            return "report failed: Agent has no assignment in this project";
        }
        String normalized = switch (status) {
            case "completed", "blocked", "working" -> status;
            default -> "working";
        };
        if (old != null) {
            project.assignments.put(reporter.getUUID(), new Assignment(reporter.getUUID(), old.deliverable,
                    normalized, truncate(evidence, 320), level.getGameTime()));
        }
        if (old == null && project.owner.equals(reporter.getUUID())) project.status = normalized;
        if ("completed".equals(normalized) && project.assignments.values().stream()
                .allMatch(assignment -> "completed".equals(assignment.status))) {
            project.status = "completed";
        }
        Villager owner = level.getEntity(project.owner) instanceof Villager villager ? villager : null;
        if (owner != null && !owner.getUUID().equals(reporter.getUUID())) {
            addInbox(owner.getUUID(), new AgentMessage(reporter.getUUID(), projectId,
                    normalized + ": " + evidence, level.getGameTime()));
            AgentRuntime.wake(owner.getUUID(), "project " + projectId + " report: " + normalized + "; " + evidence);
        }
        return "project " + projectId + " report recorded as " + normalized;
    }

    static synchronized String claimMissionTheme(ServerLevel level, Villager agent, AgentMission mission,
                                                 boolean playerDirected) {
        String topic = mission.topic();
        long now = level.getGameTime();
        THEME_CLAIMS.entrySet().removeIf(entry -> now - entry.getValue().claimedAt > 4_800L);
        if (!playerDirected && !topic.equals("survival") && !topic.equals("defense")) {
            ThemeClaim existing = THEME_CLAIMS.get(topic);
            long cooldown = topic.equals("sleep_capacity") ? 2_400L : 600L;
            if (existing != null && now - existing.claimedAt < cooldown) {
                return "mission theme '" + topic + "' is already owned by " + existing.agentName
                        + " for objective: " + existing.objective;
            }
        }
        VillagerMindState.Binding binding = VillagerMindState.get(agent.getUUID());
        String name = binding == null ? agent.getName().getString() : binding.displayName();
        THEME_CLAIMS.put(topic, new ThemeClaim(agent.getUUID(), name, topic,
                truncate(mission.objective(), 180), now));
        return "";
    }

    static synchronized void addObservation(ServerLevel level, UUID agentId, JsonObject root, long now) {
        JsonArray projects = new JsonArray();
        PROJECTS.values().stream().filter(project -> project.owner.equals(agentId)
                        || project.assignments.containsKey(agentId))
                .limit(12).forEach(project -> projects.add(project.toJson(now)));
        root.add("shared_projects", projects);
        JsonArray inbox = new JsonArray();
        Deque<AgentMessage> messages = INBOXES.get(agentId);
        if (messages != null) messages.forEach(message -> inbox.add(message.toJson(now)));
        root.add("agent_messages", inbox);
        JsonArray publicChat = new JsonArray();
        String dimension = level.dimension().identifier().toString();
        PUBLIC_CHAT.stream().filter(message -> message.dimension.equals(dimension))
                .forEach(message -> publicChat.add(message.toJson(now, agentId)));
        root.add("recent_agent_public_chat", publicChat);
        JsonArray themes = new JsonArray();
        THEME_CLAIMS.values().forEach(claim -> themes.add(claim.toJson(now)));
        root.add("recent_collective_mission_themes", themes);
    }

    static synchronized void publishSpeech(ServerLevel level, Villager speaker, String speakerName, String message) {
        long now = level.getGameTime();
        PublicSpeech latest = PUBLIC_CHAT.peekLast();
        if (latest != null && latest.speakerId.equals(speaker.getUUID()) && latest.message.equals(message)
                && now - latest.createdAt < 40L) return;
        PUBLIC_CHAT.addLast(new PublicSpeech(speaker.getUUID(), speakerName, message,
                level.dimension().identifier().toString(), now));
        while (PUBLIC_CHAT.size() > 32) PUBLIC_CHAT.removeFirst();
    }

    static synchronized void markInboxRead(UUID agentId) {
        Deque<AgentMessage> inbox = INBOXES.get(agentId);
        if (inbox != null) inbox.clear();
    }

    static synchronized void reset() {
        PROJECTS.clear();
        INBOXES.clear();
        PUBLIC_CHAT.clear();
        THEME_CLAIMS.clear();
    }

    private static void addInbox(UUID target, AgentMessage message) {
        Deque<AgentMessage> inbox = INBOXES.computeIfAbsent(target, ignored -> new ArrayDeque<>());
        inbox.addLast(message);
        while (inbox.size() > 16) inbox.removeFirst();
    }

    private static String truncate(String value, int max) {
        String safe = value == null ? "" : value.strip();
        return safe.length() <= max ? safe : safe.substring(0, max);
    }

    private static final class Project {
        private final String id;
        private final String objective;
        private final UUID owner;
        private final Map<UUID, Assignment> assignments;
        private String status;

        private Project(String id, String objective, UUID owner, Map<UUID, Assignment> assignments, String status) {
            this.id = id;
            this.objective = objective;
            this.owner = owner;
            this.assignments = assignments;
            this.status = status;
        }

        private JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("project_id", id);
            root.addProperty("objective", objective);
            root.addProperty("owner_uuid", owner.toString());
            root.addProperty("status", status);
            JsonArray values = new JsonArray();
            assignments.values().forEach(assignment -> values.add(assignment.toJson(now)));
            root.add("assignments", values);
            return root;
        }
    }

    private record Assignment(UUID agentId, String deliverable, String status, String evidence, long updatedAt) {
        private JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("agent_uuid", agentId.toString());
            root.addProperty("deliverable", deliverable);
            root.addProperty("status", status);
            root.addProperty("evidence", evidence);
            root.addProperty("ticks_since_update", Math.max(0L, now - updatedAt));
            return root;
        }
    }

    private record AgentMessage(UUID senderId, String projectId, String message, long createdAt) {
        private JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("sender_uuid", senderId.toString());
            root.addProperty("project_id", projectId);
            root.addProperty("message", message);
            root.addProperty("ticks_ago", Math.max(0L, now - createdAt));
            return root;
        }
    }

    private record PublicSpeech(UUID speakerId, String speakerName, String message,
                                String dimension, long createdAt) {
        private JsonObject toJson(long now, UUID observerId) {
            JsonObject root = new JsonObject();
            root.addProperty("speaker_uuid", speakerId.toString());
            root.addProperty("speaker_name", speakerName);
            root.addProperty("message", message);
            root.addProperty("spoken_by_me", speakerId.equals(observerId));
            root.addProperty("ticks_ago", Math.max(0L, now - createdAt));
            return root;
        }
    }

    private record ThemeClaim(UUID agentId, String agentName, String topic, String objective, long claimedAt) {
        private JsonObject toJson(long now) {
            JsonObject root = new JsonObject();
            root.addProperty("agent_uuid", agentId.toString());
            root.addProperty("agent_name", agentName);
            root.addProperty("topic", topic);
            root.addProperty("objective", objective);
            root.addProperty("ticks_ago", Math.max(0L, now - claimedAt));
            return root;
        }
    }
}
