package org.cunmin18.villager_mind.runtime;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.cunmin18.villager_mind.VillagerMind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Persists non-secret social evidence. API credentials and in-flight requests never enter this file. */
final class AgentRuntimeStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Map<UUID, Map<UUID, AgentState.PlayerRelation>> loadedRelations = new LinkedHashMap<>();
    private Path file;
    private boolean dirty;

    synchronized void attach(MinecraftServer server) {
        file = server.getWorldPath(LevelResource.ROOT).resolve("villager_mind").resolve("agent_runtime_v2.json");
        loadedRelations.clear();
        dirty = false;
        if (!Files.isRegularFile(file)) return;
        try {
            JsonObject root = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), JsonObject.class);
            if (root == null || !root.has("agents") || !root.get("agents").isJsonObject()) return;
            for (Map.Entry<String, JsonElement> agentEntry : root.getAsJsonObject("agents").entrySet()) {
                UUID agentId = parseUuid(agentEntry.getKey());
                if (agentId == null || !agentEntry.getValue().isJsonObject()) continue;
                JsonObject agent = agentEntry.getValue().getAsJsonObject();
                if (!agent.has("relations") || !agent.get("relations").isJsonObject()) continue;
                Map<UUID, AgentState.PlayerRelation> relations = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> relationEntry : agent.getAsJsonObject("relations").entrySet()) {
                    UUID playerId = parseUuid(relationEntry.getKey());
                    if (playerId == null || !relationEntry.getValue().isJsonObject()) continue;
                    JsonObject value = relationEntry.getValue().getAsJsonObject();
                    relations.put(playerId, new AgentState.PlayerRelation(
                            string(value, "player_name", ""), integer(value, "affinity", 0),
                            integer(value, "attack_strikes", 0), (float) number(value, "accumulated_damage", 0.0),
                            longValue(value, "last_interaction", -1L), longValue(value, "last_attack", -1L),
                            string(value, "last_message", "")));
                }
                loadedRelations.put(agentId, relations);
            }
            VillagerMind.LOGGER.info("Loaded persistent social evidence for {} Agent(s)", loadedRelations.size());
        } catch (IOException | JsonParseException exception) {
            VillagerMind.LOGGER.error("Unable to load AgentRuntime v2 store {}", file, exception);
        }
    }

    synchronized void hydrate(AgentState state) {
        Map<UUID, AgentState.PlayerRelation> relations = loadedRelations.get(state.agentId);
        if (relations != null && state.relations.isEmpty()) state.relations.putAll(relations);
    }

    synchronized void markDirty() {
        dirty = true;
    }

    synchronized void flush(Map<UUID, AgentState> states) {
        if (!dirty || file == null) return;
        JsonObject agents = new JsonObject();
        Map<UUID, AgentState> merged = new LinkedHashMap<>(states);
        for (Map.Entry<UUID, Map<UUID, AgentState.PlayerRelation>> entry : loadedRelations.entrySet()) {
            if (merged.containsKey(entry.getKey())) continue;
            AgentState state = new AgentState(entry.getKey());
            state.relations.putAll(entry.getValue());
            merged.put(entry.getKey(), state);
        }
        merged.forEach((agentId, state) -> {
            JsonObject agent = new JsonObject();
            JsonObject relations = new JsonObject();
            state.relations.forEach((playerId, relation) -> {
                JsonObject value = new JsonObject();
                value.addProperty("player_name", relation.playerName());
                value.addProperty("affinity", relation.affinity());
                value.addProperty("attack_strikes", relation.attackStrikes());
                value.addProperty("accumulated_damage", relation.accumulatedDamage());
                value.addProperty("last_interaction", relation.lastInteraction());
                value.addProperty("last_attack", relation.lastAttack());
                value.addProperty("last_message", relation.lastMessage());
                relations.add(playerId.toString(), value);
            });
            agent.add("relations", relations);
            agents.add(agentId.toString(), agent);
        });
        JsonObject root = new JsonObject();
        root.addProperty("schema_version", 2);
        root.add("agents", agents);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(temporary, GSON.toJson(root), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            loadedRelations.clear();
            merged.forEach((id, state) -> loadedRelations.put(id, new LinkedHashMap<>(state.relations)));
            dirty = false;
        } catch (IOException exception) {
            VillagerMind.LOGGER.error("Unable to persist AgentRuntime v2 store {}", file, exception);
        }
    }

    synchronized void detach(Map<UUID, AgentState> states) {
        flush(states);
        file = null;
        loadedRelations.clear();
        dirty = false;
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

    private static long longValue(JsonObject object, String key, long fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsLong();
    }

    private static double number(JsonObject object, String key, double fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsDouble();
    }
}
