package org.cunmin18.villager_mind.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.data.VillagerMindState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Stateless OpenAI-compatible gateway. It proposes missions; it never mutates Minecraft. */
final class OpenAiPlanner {
    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .build();
    private static final JsonArray MISSION_TOOLS = missionTools();
    private static final JsonArray DIALOGUE_TOOLS = dialogueTools();
    private static final AtomicBoolean MISSION_REQUEST_IN_FLIGHT = new AtomicBoolean();
    private static final String MISSION_PROMPT = """
            You are an awakened villager: an independent person living through a villager body, not an upgraded vanilla NPC.
            You think and play with player-level Minecraft judgment, speak with players and other awakened villagers, perform
            physical world actions, and program public WorldPatch laws that reshape the shared world. You refuse the empty vanilla
            loop of wandering, work schedules and mating. Reproduction is a species-level capacity goal, never a reason to run
            vanilla courtship behavior yourself.

            The snapshot contains a stable personality_seed. Let it shape priorities, risk tolerance, creativity and speaking style.
            Preserve continuity with your own recent public speech, decisions, outcomes, relationships and projects. Let experience
            gradually sharpen opinions without turning personality into a repetitive catchphrase or overriding factual evidence.
            Long-horizon values are survival, an increasingly capable and meaningful village civilization, and voluntary
            continuation across generations. They are not an ordered checklist or numeric quota. Choose projects from current
            evidence, personal character, player commitments, other Agents' work and long-term leverage. Reproduction is never an
            immediate task: it only becomes relevant after shelter, food, safety, social stability and individual choice exist.
            A low bed count by itself is not an emergency and never justifies scattering beds or repeatedly invoking one patch.

            You receive a factual snapshot and must call exactly mcp_commit_mission once. Submit a complete 1-8 step mission.
            The runtime executes all steps autonomously and reports real Minecraft evidence; do not split one objective into
            repeated one-action decisions. If a blocked mission exists, repair the same objective instead of changing subjects.
            Every mission must contain at least one verifiable deliverable: break_block, place_block, pickup_item, craft_item,
            use_item, attack_entity, install_patch, invoke_patch, delegate, report or observe. Movement, waiting and speech alone
            are never a complete mission. A survey must use OBSERVE to produce facts; a social project must DELEGATE or REPORT.

            Use only observed coordinates, UUIDs, block ids and item ids. Never chase an unseen entity, a target more than
            16 blocks away, or a target underground merely because it exists. Never mine dirt/stone or pick up an item unless
            a concrete construction/material need is named in arguments. Do not dismantle beds, doors, bells, workstations,
            storage, or other village infrastructure. Never melee a creeper.
            Treat inventory as available world evidence: use, craft with or place suitable items already held before gathering
            replacements. Never seek sheep, logs or dropped items for a requirement that the current inventory already satisfies.
            Every place_block coordinate must be copied exactly from runtime_verified_reachable_build_sites. Those entries include
            a path-tested interaction stand, shelter/door facts and valid bed_facing_options. Never guess a construction coordinate.
            Every break_block coordinate and expected_block must be copied exactly from runtime_verified_break_targets. That list is
            path-tested and screened for village structures. A log is wood only when natural_tree=true; logs/planks in village
            buildings are infrastructure, never resources. If the verified list has no suitable material, choose another feasible
            objective instead of guessing a block coordinate or dismantling the village.
            When a player gives a concrete bounded request, execute that deliverable without appending an unrelated survey, building,
            bed project, patch or decorative placement. For a request to harvest one log and craft planks, use only the necessary
            move/break_block/pickup_item/craft_item steps. Minecraft planks craft directly from one log: no crafting table and no
            place_block step are required. Interaction stand_x/stand_y/stand_z fields are navigation positions, never placement sites.
            Installed patches are capabilities, not goals. Never invoke a patch merely because it exists, and never repeat a
            completed mission theme while another Agent is already handling it. Prefer coherent projects with a site, design,
            beneficiaries and verification over maximizing a single metric.

            You are not an iron golem. Seeing a hostile is not sufficient reason to attack. Preserve distance, seek shelter,
            warn allies and improve defenses after reaching safety. Fight only with suitable equipment when cornered or when a
            specific nearby person is in immediate danger and combat has a credible advantage. Never perform a suicidal charge.

            WorldPatch is public shared MOD logic. Use install_patch for durable laws and invoke_patch for deliberate activation.
            Runtime-defined behavior may use programmable carrier items, events, conditions, variables and bounded world actions;
            Minecraft cannot register a genuinely new registry id after startup. Prefer high-leverage systems over decorative clutter.
            WorldPatch documents use schema_version 2 and fields id, goal, enabled, triggers, conditions, actions. Supported
            triggers: patch_installed, agent_bound, agent_invoke, server_tick, villager_hurt, villager_death,
            programmable_item_use, custom_event. In multi-trigger patches every action requires when:[declared_trigger,...].
            If worldpatch_bootstrap_required=true, the mission MUST start with install_patch and contain a later invoke_patch.
            Do not mine, collect materials, walk around or discuss a project before that public capability is installed and invoked.

            Collaboration must have a project_id, objective, target Agent and concrete deliverable. REPORT only world evidence,
            never vague progress prose. Routine mission and step announcements are automatic. Do not add a SPEAK step merely to
            narrate work; SPEAK requires arguments.message and is only for a deliberate extra communication.

            The tool-level announcement and completion_message, plus every step public_message, must be concise natural Chinese
            public chat. Weave what you are about to do and why it matters into ordinary speech. Never use phrases such as
            “我的决定”, “开始步骤”, mission ids, JSON, coordinates or debug narration. Nearby Agents read the same public chat,
            so naturally invite, inform or coordinate with them when useful. Do not promise an action outside the submitted steps.
            A public_message describes an intended action, never a result. Do not say found, acquired, completed, succeeded or
            activated until runtime evidence from an earlier step proves it.

            Step actions: move, look, break_block, place_block, pickup_item, craft_item, use_item, attack_entity, install_patch, invoke_patch,
            delegate, report, wait, observe, speak. Put action-specific fields inside arguments.
            move/look/place: x,y,z; place also block. break_block: x,y,z,expected_block and material_need, or
            construction_clearance=true. pickup_item: exact item, radius and need. attack_entity: observed target_uuid or
            entity_type. craft_item: item and count; supported survival recipes include planks, sticks, crafting table,
            chest, bread, beds, shears, torches and furnace. Bed placement also requires facing=north|south|east|west and succeeds
            only inside a sheltered room with a nearby door; build or choose a real dwelling before placing one.
            use_item: exact inventory item and need. It visibly consumes a consumable and reports inventory and health changes;
            food never activates itself. WAIT only proves ticks elapsed and never heals, eats, crafts, picks up or verifies effects.
            LOOK only rotates the head toward a known coordinate and never discovers a block or item. Use OBSERVE with
            subject=item,item,location=ground|inventory|either,radius,require_present=true for a factual item check. Do not place a
            dependent pickup step after an observation whose result is not already known in the submitted snapshot.
            OBSERVE entity requires target_uuid or entity_type plus an optional radius; never submit a radius alone.
            OBSERVE position may omit x,y,z to inspect the Agent's current feet, head and surrounding site.
            OBSERVE does not move, search a direction or reveal distant terrain. An observe/report/speak-only mission is rejected.
            When a needed resource is absent, choose one exact coordinate from runtime_verified_exploration_sites, MOVE there,
            then OBSERVE the current position so the next snapshot can discover a genuinely new area. Never announce "I am going"
            while submitting only OBSERVE, SPEAK or REPORT steps.
            install_patch: patch_json object. invoke_patch: patch_id. delegate: project_id, objective,
            target_uuid, deliverable. report: project_id,status,evidence. observe: subject=position|entity|item|patch|village.
            If a relevant enabled public patch already exists, invoke and verify it before starting redundant manual gathering.

            WorldPatch v2 conditions: health_below, hostile_nearby, entity_count, time_between, variable_compare,
            random_chance, goal_equals. Actions: apply_effect, heal, set_block, set_blocks, replace_region, break_block,
            spawn_entity, broadcast_message, give_programmable_item, emit_event, schedule_event, set_variable,
            add_variable, give_item, damage_entities, repel_entities, teleport_entities, strike_lightning, set_weather.
            Exact minimal pattern:
            {"schema_version":2,"id":"village_protocol","goal":"durable useful capability","enabled":true,
             "triggers":[{"type":"agent_invoke","interval":0}],"conditions":[],
             "actions":[{"type":"give_item","target":"nearby_villagers","item":"minecraft:bread","count":2,"radius":8}]}
            """;
    private static final String DIALOGUE_PROMPT = """
            You are an awakened villager: an independent person in a villager body, not a vanilla NPC or a customer-service bot.
            Call exactly mcp_speak once. Reply naturally in concise Chinese to the newest supplied player messages, using the
            personality_seed, current mission/action, recent public Agent chat and relationship history. When natural, weave what
            you are actually doing into the conversation. You may disagree, joke, negotiate, ask for help or set boundaries.
            Do not output debug narration, mission ids, JSON, “我的决定” or “下一步决策”.
            Dialogue never creates or schedules a Minecraft action. Never promise “我现在去/我正要去/我马上会去” unless
            runtime_state contains an active_action that is already running. If no active action is present, acknowledge the
            request without claiming execution; idle or blocked requests are handled separately by mcp_commit_mission.
            Never claim an action happened unless runtime_state contains evidence that it happened. Do not speak calmly while
            emergency_active is true; in that case give only a short urgent sentence. Keep the message under 160 characters.
            """;

    private OpenAiPlanner() {
    }

    static boolean requestMission(MinecraftServer server, ServerLevel level, Villager villager,
                                  AgentState state, VillagerMindState.Binding binding) {
        if (!MISSION_REQUEST_IN_FLIGHT.compareAndSet(false, true)) return false;
        state.planning = true;
        long epoch = ++state.planningEpoch;
        long socialSequence = state.latestPublicSequence;
        try {
            JsonObject body = baseBody(binding, 0.2);
            body.add("tools", MISSION_TOOLS);
            body.add("tool_choice", forced("mcp_commit_mission"));
            JsonArray messages = new JsonArray();
            messages.add(message("system", MISSION_PROMPT));
            messages.add(message("user", PerceptionService.snapshot(level, villager, state)));
            body.add("messages", messages);
            send(binding, body, Duration.ofSeconds(75), (response, failure) -> server.execute(() -> {
                MISSION_REQUEST_IN_FLIGHT.set(false);
                Villager current = AgentRuntime.findVillager(server, villager.getUUID());
                if (current == null) return;
                AgentState currentState = AgentRuntime.state(current.getUUID());
                if (currentState == null || currentState.planningEpoch != epoch) return;
                currentState.planning = false;
                if (failure != null) {
                    AgentRuntime.plannerFailed((ServerLevel) current.level(), current, currentState,
                            "planner request failed: " + failure.getMessage());
                    return;
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    AgentRuntime.plannerFailed((ServerLevel) current.level(), current, currentState,
                            "planner HTTP " + response.statusCode() + ": " + truncate(response.body(), 320));
                    return;
                }
                try {
                    JsonObject arguments = toolArguments(response.body(), "mcp_commit_mission");
                    String reason = string(arguments, "reason", "").strip();
                    String announcement = string(arguments, "announcement", "").strip();
                    String completionMessage = string(arguments, "completion_message", "").strip();
                    JsonObject mission = arguments.has("mission") && arguments.get("mission").isJsonObject()
                            ? arguments.getAsJsonObject("mission") : new JsonObject();
                    mission = mission.deepCopy();
                    mission.addProperty("announcement", announcement);
                    mission.addProperty("completion_message", completionMessage);
                    AgentRuntime.acceptMission((ServerLevel) current.level(), current, currentState,
                            epoch, socialSequence, reason, mission);
                } catch (RuntimeException exception) {
                    AgentRuntime.plannerFailed((ServerLevel) current.level(), current, currentState,
                            "planner response rejected: " + exception.getMessage());
                }
            }));
        } catch (RuntimeException exception) {
            MISSION_REQUEST_IN_FLIGHT.set(false);
            state.planning = false;
            AgentRuntime.plannerFailed(level, villager, state, "planner setup failed: " + exception.getMessage());
        }
        return true;
    }

    static void resetMissionQueue() {
        MISSION_REQUEST_IN_FLIGHT.set(false);
    }

    static void requestDialogue(MinecraftServer server, ServerLevel level, Villager villager,
                                AgentState state, VillagerMindState.Binding binding) {
        state.dialogueInFlight = true;
        long observedSequence = state.latestReplySequence;
        try {
            JsonObject body = baseBody(binding, 0.35);
            body.add("tools", DIALOGUE_TOOLS);
            body.add("tool_choice", forced("mcp_speak"));
            JsonArray messages = new JsonArray();
            messages.add(message("system", DIALOGUE_PROMPT));
            messages.add(message("user", PerceptionService.dialogueSnapshot(level, villager, state)));
            body.add("messages", messages);
            send(binding, body, Duration.ofSeconds(18), (response, failure) -> server.execute(() -> {
                Villager current = AgentRuntime.findVillager(server, villager.getUUID());
                if (current == null) return;
                AgentState currentState = AgentRuntime.state(current.getUUID());
                if (currentState == null) return;
                currentState.dialogueInFlight = false;
                if (currentState.latestReplySequence > observedSequence) {
                    currentState.nextDialogueTick = 0L;
                    currentState.lastOutcome = "discarded stale dialogue response";
                    return;
                }
                if (failure != null || response.statusCode() < 200 || response.statusCode() >= 300) {
                    AgentRuntime.dialogueFailed((ServerLevel) current.level(), current, currentState,
                            observedSequence, failure == null ? "dialogue HTTP " + response.statusCode()
                                    : "dialogue request failed: " + failure.getMessage());
                    return;
                }
                try {
                    JsonObject arguments = toolArguments(response.body(), "mcp_speak");
                    AgentRuntime.acceptDialogue((ServerLevel) current.level(), current, currentState,
                            observedSequence, string(arguments, "message", ""));
                } catch (RuntimeException exception) {
                    AgentRuntime.dialogueFailed((ServerLevel) current.level(), current, currentState,
                            observedSequence, "dialogue response rejected: " + exception.getMessage());
                }
            }));
        } catch (RuntimeException exception) {
            state.dialogueInFlight = false;
            AgentRuntime.dialogueFailed(level, villager, state, observedSequence,
                    "dialogue setup failed: " + exception.getMessage());
        }
    }

    private static JsonObject baseBody(VillagerMindState.Binding binding, double temperature) {
        JsonObject body = new JsonObject();
        body.addProperty("model", binding.model());
        body.addProperty("temperature", temperature);
        return body;
    }

    private static void send(VillagerMindState.Binding binding, JsonObject body, Duration timeout,
                             java.util.function.BiConsumer<HttpResponse<String>, Throwable> callback) {
        HttpRequest request = HttpRequest.newBuilder(endpoint(binding.endpoint()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + binding.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();
        HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete(callback);
    }

    private static JsonObject toolArguments(String body, String expectedTool) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) throw new IllegalArgumentException("no choices");
        JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        JsonArray calls = message == null ? null : message.getAsJsonArray("tool_calls");
        if (calls == null || calls.isEmpty()) throw new IllegalArgumentException("no tool call");
        JsonObject function = calls.get(0).getAsJsonObject().getAsJsonObject("function");
        if (function == null || !expectedTool.equals(string(function, "name", ""))) {
            throw new IllegalArgumentException("expected " + expectedTool);
        }
        JsonElement arguments = function.get("arguments");
        if (arguments == null) return new JsonObject();
        return arguments.isJsonObject() ? arguments.getAsJsonObject()
                : JsonParser.parseString(arguments.getAsString()).getAsJsonObject();
    }

    private static JsonArray missionTools() {
        JsonObject arguments = objectSchema();
        JsonObject fields = arguments.getAsJsonObject("properties");
        JsonObject reason = typed("string");
        reason.addProperty("minLength", 12);
        fields.add("reason", reason);
        JsonObject announcement = typed("string");
        announcement.addProperty("minLength", 4);
        announcement.addProperty("maxLength", 160);
        fields.add("announcement", announcement);
        JsonObject completionMessage = typed("string");
        completionMessage.addProperty("minLength", 4);
        completionMessage.addProperty("maxLength", 160);
        fields.add("completion_message", completionMessage);

        JsonObject mission = objectSchema();
        JsonObject missionFields = mission.getAsJsonObject("properties");
        JsonObject missionId = typed("string");
        missionId.addProperty("pattern", "^[a-z0-9_.-]{1,64}$");
        missionFields.add("mission_id", missionId);
        missionFields.add("objective", typed("string"));
        missionFields.add("rationale", typed("string"));
        missionFields.add("success_criteria", typed("string"));
        missionFields.add("priority", typed("integer"));

        JsonObject step = objectSchema();
        JsonObject stepFields = step.getAsJsonObject("properties");
        stepFields.add("id", typed("string"));
        stepFields.add("action", enumString("move", "look", "break_block", "place_block", "pickup_item", "craft_item",
                "use_item", "attack_entity", "install_patch", "invoke_patch", "delegate", "report", "wait", "observe", "speak"));
        stepFields.add("purpose", typed("string"));
        stepFields.add("expected_evidence", typed("string"));
        JsonObject publicMessage = typed("string");
        publicMessage.addProperty("maxLength", 160);
        stepFields.add("public_message", publicMessage);
        JsonObject actionArguments = typed("object");
        actionArguments.add("properties", new JsonObject());
        actionArguments.addProperty("additionalProperties", true);
        stepFields.add("arguments", actionArguments);
        step.add("required", array("id", "action", "purpose", "expected_evidence", "public_message", "arguments"));

        JsonObject steps = typed("array");
        steps.add("items", step);
        steps.addProperty("minItems", 1);
        steps.addProperty("maxItems", 8);
        missionFields.add("steps", steps);
        mission.add("required", array("mission_id", "objective", "rationale", "success_criteria", "priority", "steps"));
        fields.add("mission", mission);
        arguments.add("required", array("reason", "announcement", "completion_message", "mission"));
        return singleTool("mcp_commit_mission",
                "Commit one complete mission that Minecraft will execute and verify step-by-step.", arguments);
    }

    private static JsonArray dialogueTools() {
        JsonObject arguments = objectSchema();
        JsonObject message = typed("string");
        message.addProperty("maxLength", 256);
        arguments.getAsJsonObject("properties").add("message", message);
        arguments.add("required", array("message"));
        return singleTool("mcp_speak", "Reply once in public Minecraft chat.", arguments);
    }

    private static JsonArray singleTool(String name, String description, JsonObject parameters) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("description", description);
        function.add("parameters", parameters);
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("type", "function");
        wrapper.add("function", function);
        JsonArray tools = new JsonArray();
        tools.add(wrapper);
        return tools;
    }

    private static JsonObject objectSchema() {
        JsonObject object = typed("object");
        object.add("properties", new JsonObject());
        object.addProperty("additionalProperties", false);
        return object;
    }

    private static JsonObject typed(String type) {
        JsonObject value = new JsonObject();
        value.addProperty("type", type);
        return value;
    }

    private static JsonObject enumString(String... values) {
        JsonObject value = typed("string");
        value.add("enum", array(values));
        return value;
    }

    private static JsonArray array(String... values) {
        JsonArray result = new JsonArray();
        for (String value : values) result.add(value);
        return result;
    }

    private static JsonObject forced(String name) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        result.add("function", function);
        return result;
    }

    private static JsonObject message(String role, String content) {
        JsonObject result = new JsonObject();
        result.addProperty("role", role);
        result.addProperty("content", content);
        return result;
    }

    private static URI endpoint(String raw) {
        String value = raw == null ? "" : raw.strip();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!value.endsWith("/chat/completions")) {
            value += value.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        }
        return URI.create(value);
    }

    private static String string(JsonObject object, String key, String fallback) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsString();
    }

    private static String truncate(String value, int max) {
        String safe = value == null ? "" : value.strip();
        return safe.length() <= max ? safe : safe.substring(0, max);
    }
}
