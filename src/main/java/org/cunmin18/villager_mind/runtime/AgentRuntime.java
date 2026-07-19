package org.cunmin18.villager_mind.runtime;

import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.data.VillagerMindState;
import org.cunmin18.villager_mind.worldpatch.WorldPatchEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * New runtime ownership model: perception appends facts, one arbiter selects emergency or mission,
 * and one executor owns the body. No dialogue/defense/project subsystem may directly seize it.
 */
public final class AgentRuntime {
    private static final Map<UUID, AgentState> STATES = new ConcurrentHashMap<>();
    private static final AgentRuntimeStore STORE = new AgentRuntimeStore();
    private static final AtomicLong PUBLIC_SEQUENCE = new AtomicLong();
    private static final Set<String> STRONG_INSULTS = Set.of(
            "傻逼", "煞笔", "智障", "弱智", "脑残", "废物", "垃圾", "蠢货", "白痴", "滚蛋", "去死",
            "fuck", "idiot", "stupid", "moron", "trash"
    );
    private static final Set<String> INSULTS = Set.of(
            "蠢", "傻", "笨", "没用", "恶心", "讨厌", "闭嘴", "混蛋", "有病"
    );
    private static final Set<String> PRAISE = Set.of(
            "谢谢", "感谢", "辛苦", "厉害", "聪明", "真棒", "好样的", "干得好", "喜欢你", "朋友",
            "牛逼", "牛掰", "靠谱", "可爱", "爱你", "great", "smart", "thanks", "good job"
    );
    private static final Set<String> APOLOGIES = Set.of("对不起", "抱歉", "我错了", "原谅", "sorry");
    private static final Set<String> VILLAGE_THREATS = Set.of(
            "炸村", "炸毁村", "摧毁村", "毁掉村", "烧村", "拆村", "tnt", "杀村民", "杀光村民",
            "攻击村民", "我要开炸", "追着村民", "destroy the village", "kill the villagers"
    );
    private static final Set<String> TAUNTS = Set.of(
            "有种", "来打我", "来抓我", "不服", "敢不敢", "胆小", "懦夫", "怂", "loser", "catch me"
    );

    private AgentRuntime() {
    }

    public static void tick(MinecraftServer server) {
        long now = server.getTickCount();
        for (Map.Entry<UUID, VillagerMindState.Binding> bindingEntry : VillagerMindState.bindings()) {
            Villager villager = findVillager(server, bindingEntry.getKey());
            if (villager == null || !villager.isAlive() || villager.isBaby()) continue;
            ServerLevel level = (ServerLevel) villager.level();
            AgentState state = stateFor(villager.getUUID());
            state.prune(level.getGameTime());
            villager.getNavigation().setCanFloat(true);
            villager.getNavigation().setCanOpenDoors(true);

            updateEmergency(level, villager, state);
            tickOwnedAction(level, villager, state);
            if (state.action == null) {
                if (state.emergency != null) {
                    startEmergency(level, villager, state);
                } else if (state.mission != null && state.mission.status() == AgentMission.Status.ACTIVE) {
                    startMissionStep(level, villager, state);
                }
            }

            boolean needsMission = state.mission == null || state.mission.isDone() || state.mission.needsRevision();
            VillagerMindState.Binding binding = bindingEntry.getValue();
            // An idle or blocked Agent must answer player requests through a real mission. Dialogue is
            // allowed only while a physical action is already running, so chat cannot promise movement
            // that the executor never received.
            if (!needsMission && state.action != null && !state.playerInbox.isEmpty() && binding.chatEnabled()
                    && state.emergency == null && !state.dialogueInFlight && !state.planning
                    && now >= state.nextDialogueTick) {
                OpenAiPlanner.requestDialogue(server, level, villager, state, binding);
            }
            if (needsMission && state.emergency == null && state.action == null && !state.planning
                    && now >= state.nextDecisionTick) {
                state.nextDecisionTick = now + (OpenAiPlanner.requestMission(server, level, villager, state, binding)
                        ? 100L : 20L);
            }
        }
        if (now % 100L == 0L) STORE.flush(STATES);
    }

    public static void onServerStarted(MinecraftServer server) {
        STATES.clear();
        AgentCollective.reset();
        OpenAiPlanner.resetMissionQueue();
        PUBLIC_SEQUENCE.set(0L);
        STORE.attach(server);
        VillagerMind.LOGGER.info("AgentRuntime v2 started with unified ownership");
    }

    public static void onServerStopped(MinecraftServer server) {
        STORE.detach(STATES);
        resetAll();
    }

    public static void onBound(ServerLevel level, Villager villager) {
        reset(level, villager);
        AgentState state = stateFor(villager.getUUID());
        state.addEvent(new AgentState.AgentEvent("bound", AgentState.EventType.COLLABORATION, 20,
                null, "Agent binding activated; inspect the world and commit a useful mission",
                level.getGameTime(), level.getGameTime() + 200L));
        state.nextDecisionTick = 0L;
        speak(level, villager, "我先看看村子的处境，把最紧要的缺口找出来，然后就动手。 ");
    }

    public static void reset(ServerLevel level, Villager villager) {
        AgentState removed = STATES.get(villager.getUUID());
        if (removed != null) {
            STORE.markDirty();
            STORE.flush(STATES);
        }
        STATES.remove(villager.getUUID());
        if (removed != null && removed.action != null) ActionExecutor.abort(level, villager, removed.action);
        villager.getNavigation().stop();
    }

    public static void resetAll() {
        STATES.clear();
        AgentCollective.reset();
    }

    public static void onDeath(Villager villager) {
        STATES.remove(villager.getUUID());
    }

    public static void onPlayerChat(ServerPlayer player, String rawMessage) {
        String message = truncate(rawMessage, 320);
        if (message.isBlank()) return;
        ServerLevel level = player.level();
        List<Recipient> recipients = new ArrayList<>();
        List<Recipient> addressed = new ArrayList<>();
        for (Map.Entry<UUID, VillagerMindState.Binding> entry : VillagerMindState.bindings()) {
            Entity entity = level.getEntity(entry.getKey());
            if (!(entity instanceof Villager villager) || !villager.isAlive()) continue;
            AgentState state = stateFor(villager.getUUID());
            Recipient recipient = new Recipient(villager, entry.getValue(), state);
            recipients.add(recipient);
            if (mentions(message, entry.getValue().displayName())) addressed.add(recipient);
        }
        if (recipients.isEmpty()) return;
        Recipient replyOwner = (addressed.isEmpty() ? recipients : addressed).stream()
                .min(Comparator.comparingDouble(recipient -> recipient.villager.distanceToSqr(player)))
                .orElse(recipients.getFirst());
        long sequence = PUBLIC_SEQUENCE.incrementAndGet();
        int severity = threatSeverity(message);
        long now = level.getGameTime();
        for (Recipient recipient : recipients) {
            AgentState state = recipient.state;
            AgentState.PlayerRelation old = state.relations.getOrDefault(player.getUUID(),
                    new AgentState.PlayerRelation(player.getGameProfile().name(), 0, 0, 0.0F,
                            -1L, -1L, ""));
            int delta = sentiment(message);
            if (old.lastMessage().equalsIgnoreCase(message) && now - old.lastInteraction() < 100L) delta = 0;
            int affinity = clamp(old.affinity() + delta, -100, 100);
            if (contains(message, APOLOGIES) && affinity >= -20) {
                old = new AgentState.PlayerRelation(old.playerName(), old.affinity(), 0, 0.0F,
                        old.lastInteraction(), -1L, old.lastMessage());
            }
            state.relations.put(player.getUUID(), old.withMessage(player.getGameProfile().name(), affinity, now, message));
            state.latestPublicSequence = sequence;
            if (severity > 0) {
                state.addEvent(new AgentState.AgentEvent("player-threat:" + player.getUUID(),
                        AgentState.EventType.PLAYER_THREAT, severity >= 2 ? 80 : 60, player.getUUID(),
                        message, now, now + 600L));
            } else {
                state.addEvent(new AgentState.AgentEvent("player-speech:" + player.getUUID(),
                        AgentState.EventType.PLAYER_SPEECH, 30, player.getUUID(), message,
                        now, now + 400L));
            }
            if (recipient == replyOwner) {
                boolean directlyAddressed = !addressed.isEmpty();
                state.playerInbox.addLast(new AgentState.PlayerMessage(sequence, player.getUUID(),
                        player.getGameProfile().name(), message, affinity, directlyAddressed, now));
                state.latestReplySequence = sequence;
                state.nextDialogueTick = 0L;
            }
            wake(villagerId(recipient), "public player chat changed social evidence");
        }
        STORE.markDirty();
    }

    public static void onHurt(Villager victim, Entity attacker, float damage) {
        if (attacker == null || attacker == victim || !(victim.level() instanceof ServerLevel level)
                || VillagerMindState.get(victim.getUUID()) == null) return;
        AgentState state = stateFor(victim.getUUID());
        long now = level.getGameTime();
        if (attacker instanceof ServerPlayer player) {
            AgentState.PlayerRelation old = state.relations.getOrDefault(player.getUUID(),
                    new AgentState.PlayerRelation(player.getGameProfile().name(), 0, 0, 0.0F,
                            -1L, -1L, ""));
            boolean sameIncident = old.lastAttack() >= 0L && now - old.lastAttack() <= 200L;
            int strikes = sameIncident ? old.attackStrikes() + 1 : 1;
            float accumulated = sameIncident ? old.accumulatedDamage() + damage : damage;
            int penalty = strikes == 1 && accumulated < 4.0F ? -5 : -20;
            AgentState.PlayerRelation updated = old.withAttack(player.getGameProfile().name(), strikes,
                    accumulated, clamp(old.affinity() + penalty, -100, 100), now);
            state.relations.put(player.getUUID(), updated);
            if (strikes == 1 && accumulated < 4.0F) {
                state.addEvent(new AgentState.AgentEvent("accident:" + player.getUUID(),
                        AgentState.EventType.ATTACKED, 45, player.getUUID(),
                        "single low-damage player hit; warn but do not attack", now, now + 120L));
                speak(level, victim, player.getGameProfile().name()
                        + "，你刚才打到我了。若是误伤就停手；我不会因为一下误伤把你当敌人。");
            } else {
                state.addEvent(new AgentState.AgentEvent("attacked:" + player.getUUID(),
                        AgentState.EventType.ATTACKED, 95, player.getUUID(),
                        "repeated/severe player attack: strikes=" + strikes + ", damage=" + accumulated,
                        now, now + 400L));
            }
        } else {
            state.addEvent(new AgentState.AgentEvent("attacked:" + attacker.getUUID(),
                    AgentState.EventType.ATTACKED, 95, attacker.getUUID(),
                    "entity physically attacked Agent for " + damage + " damage", now, now + 1200L));
        }
        wake(victim.getUUID(), "physical attack preempted normal work");
        STORE.markDirty();
    }

    public static boolean shouldSuppressVanillaBrain(ServerLevel level, Villager villager) {
        return VillagerMindState.get(villager.getUUID()) != null;
    }

    static AgentState state(UUID id) {
        return STATES.get(id);
    }

    static void wake(UUID id, String evidence) {
        AgentState state = stateFor(id);
        state.nextDecisionTick = 0L;
        state.lastOutcome = truncate(evidence, 512);
    }

    static void acceptMission(ServerLevel level, Villager villager, AgentState state, long epoch,
                              long observedSocialSequence, String reason, JsonObject document) {
        if (state.planningEpoch != epoch) return;
        if (state.emergency != null) {
            state.lastOutcome = "discarded stale mission because an emergency changed priorities";
            state.nextDecisionTick = 0L;
            return;
        }
        if (state.latestPublicSequence > observedSocialSequence) {
            state.lastOutcome = "discarded stale mission because newer public chat changed evidence";
            state.nextDecisionTick = 0L;
            return;
        }
        AgentMission.ParseResult parsed = AgentMission.parse(document, level.getGameTime());
        if (!parsed.success()) {
            plannerFailed(level, villager, state, "mission rejected: " + parsed.error());
            return;
        }
        if (!WorldPatchEngine.get().hasEnabledPrograms()) {
            AgentMission.Step first = parsed.mission().currentStep();
            if (first == null || first.action() != AgentMission.ActionType.INSTALL_PATCH
                    || !parsed.mission().containsAction(AgentMission.ActionType.INVOKE_PATCH)) {
                plannerFailed(level, villager, state,
                        "mission rejected: worldpatch_bootstrap_required demands install_patch first and invoke_patch later");
                return;
            }
        }
        String placementError = parsed.mission().placementSiteError(state.observedBuildSites);
        if (!placementError.isBlank()) {
            VillagerMind.LOGGER.warn("[Agent {}] rejected mission document: {}", villager.getUUID(),
                    truncate(document.toString(), 2400));
            plannerFailed(level, villager, state, "mission rejected: " + placementError
                    + "; choose coordinates exactly from runtime_verified_reachable_build_sites");
            return;
        }
        String breakError = parsed.mission().breakTargetError(state.observedBreakTargets);
        if (!breakError.isBlank()) {
            VillagerMind.LOGGER.warn("[Agent {}] rejected mission document: {}", villager.getUUID(),
                    truncate(document.toString(), 2400));
            plannerFailed(level, villager, state, "mission rejected: " + breakError
                    + "; copy break coordinates exactly from runtime_verified_break_targets");
            return;
        }
        String liveBreakError = parsed.mission().liveBreakTargetError(level, villager);
        if (!liveBreakError.isBlank()) {
            VillagerMind.LOGGER.warn("[Agent {}] rejected stale break mission document: {}", villager.getUUID(),
                    truncate(document.toString(), 2400));
            plannerFailed(level, villager, state, "mission rejected: " + liveBreakError
                    + "; take a fresh snapshot and choose a currently verified resource");
            return;
        }
        boolean playerDirected = state.playerInbox.stream()
                .anyMatch(message -> message.sequence() <= observedSocialSequence);
        String themeConflict = AgentCollective.claimMissionTheme(level, villager, parsed.mission(), playerDirected);
        if (!themeConflict.isBlank()) {
            plannerFailed(level, villager, state, "mission rejected: " + themeConflict
                    + "; choose a materially different project using current evidence");
            return;
        }
        state.mission = parsed.mission();
        state.lastAnnouncedStep = state.mission.id() + ":" + state.mission.currentStep().id();
        state.lastDecisionReason = truncate(reason, 512);
        state.lastOutcome = "mission committed: " + state.mission.id();
        state.playerInbox.removeIf(message -> message.sequence() <= observedSocialSequence);
        AgentCollective.markInboxRead(villager.getUUID());
        speak(level, villager, state.mission.announcement());
        debug(level, villager, "任务 " + state.mission.id() + "：" + reason);
        VillagerMind.LOGGER.info("[Agent {}] committed mission {}: {}",
                villager.getUUID(), state.mission.id(), truncate(reason, 320));
        // Commit, announcement and body hand-off are one server-thread transaction. A sentence such
        // as “我现在去做” can therefore never exist without the matching AgentAction START.
        startMissionStep(level, villager, state);
    }

    static void plannerFailed(ServerLevel level, Villager villager, AgentState state, String error) {
        state.planning = false;
        state.lastOutcome = truncate(error, 512);
        state.nextDecisionTick = level.getServer().getTickCount() + (error.contains("429") ? 600L : 200L);
        debug(level, villager, error);
        VillagerMind.LOGGER.warn("[Agent {}] {}", villager.getUUID(), error);
    }

    static void acceptDialogue(ServerLevel level, Villager villager, AgentState state,
                               long observedSequence, String message) {
        if (state.latestReplySequence > observedSequence || state.emergency != null) {
            state.nextDialogueTick = 0L;
            return;
        }
        ActionExecutor.Outcome result = speak(level, villager, message);
        if (!result.success()) {
            dialogueFailed(level, villager, state, observedSequence, result.evidence());
            return;
        }
        state.playerInbox.removeIf(value -> value.sequence() <= observedSequence);
        state.nextDialogueTick = state.playerInbox.isEmpty() ? level.getServer().getTickCount() + 20L : 0L;
        state.lastOutcome = result.evidence();
    }

    static void dialogueFailed(ServerLevel level, Villager villager, AgentState state,
                               long observedSequence, String error) {
        if (state.emergency != null || state.latestReplySequence > observedSequence) {
            state.nextDialogueTick = 0L;
            return;
        }
        AgentState.PlayerMessage latest = state.playerInbox.stream()
                .filter(message -> message.sequence() <= observedSequence).reduce((left, right) -> right).orElse(null);
        if (latest != null) {
            AgentState.PlayerRelation relation = state.relations.get(latest.playerId());
            String fallback = relation != null && relation.affinity() < -30
                    ? latest.playerName() + "，我听见了。继续挑衅只会降低我与你合作的意愿。"
                    : latest.playerName() + "，我听见了：“" + truncate(latest.message(), 72) + "”。";
            speak(level, villager, fallback);
            state.playerInbox.removeIf(message -> message.sequence() <= observedSequence);
        }
        state.lastOutcome = truncate(error, 512);
        state.nextDialogueTick = state.playerInbox.isEmpty() ? level.getServer().getTickCount() + 40L : 0L;
    }

    static ActionExecutor.Outcome speak(ServerLevel level, Villager villager, String message) {
        String safe = truncate(message, 256);
        if (safe.isBlank()) return ActionExecutor.Outcome.failure("empty speech rejected");
        VillagerMindState.Binding binding = VillagerMindState.get(villager.getUUID());
        if (binding == null) return ActionExecutor.Outcome.failure("speaker is not a bound Agent");
        AgentCollective.publishSpeech(level, villager, binding.displayName(), safe);
        VillagerMind.LOGGER.info("[AgentSpeech {}] <{}> {}", villager.getUUID(), binding.displayName(), safe);
        if (!binding.chatEnabled()) return ActionExecutor.Outcome.success("public speech shared with Agents but hidden from players");
        Component component = Component.literal("<" + binding.displayName() + "> " + safe);
        for (Player player : level.players()) player.sendSystemMessage(component);
        return ActionExecutor.Outcome.success("public speech sent: " + safe);
    }

    static boolean canPerceive(Villager observer, Entity target) {
        if (target == null || !target.isAlive() || observer.distanceToSqr(target) > 24.0 * 24.0) return false;
        if (target instanceof ServerPlayer player) {
            return player.gameMode.getGameModeForPlayer() == GameType.SURVIVAL
                    && !player.isInvisible() && observer.hasLineOfSight(player);
        }
        return !target.isInvisible() && observer.hasLineOfSight(target);
    }

    public static boolean isThreat(Villager observer, LivingEntity entity) {
        if (entity == observer || !canPerceive(observer, entity)) return false;
        if (entity instanceof Enemy) return true;
        AgentState state = STATES.get(observer.getUUID());
        if (state == null) return false;
        if (entity instanceof ServerPlayer player) {
            AgentState.PlayerRelation relation = state.relations.get(player.getUUID());
            if (relation == null) return false;
            boolean recentAttack = relation.lastAttack() >= 0L
                    && observer.level().getGameTime() - relation.lastAttack() <= 400L
                    && (relation.attackStrikes() >= 2 || relation.accumulatedDamage() >= 6.0F);
            return recentAttack;
        }
        return state.events.stream().anyMatch(event -> event.type() == AgentState.EventType.ATTACKED
                && entity.getUUID().equals(event.sourceId()));
    }

    static boolean canAttack(Villager observer, LivingEntity target) {
        if (target instanceof Creeper || VillagerMindState.get(target.getUUID()) != null) return false;
        if (!canPerceive(observer, target) || observer.distanceToSqr(target) > 16.0 * 16.0) return false;
        if (target instanceof Enemy) return true;
        AgentState state = STATES.get(observer.getUUID());
        if (state == null) return false;
        if (target instanceof ServerPlayer player) {
            AgentState.PlayerRelation relation = state.relations.get(player.getUUID());
            if (relation == null) return false;
            boolean attacked = relation.lastAttack() >= 0L
                    && observer.level().getGameTime() - relation.lastAttack() <= 400L
                    && (relation.attackStrikes() >= 2 || relation.accumulatedDamage() >= 6.0F);
            boolean explicitThreat = relation.affinity() <= -50 && state.events.stream()
                    .anyMatch(event -> event.type() == AgentState.EventType.PLAYER_THREAT
                            && player.getUUID().equals(event.sourceId()) && event.priority() >= 80);
            return attacked || explicitThreat;
        }
        return state.events.stream().anyMatch(event -> event.type() == AgentState.EventType.ATTACKED
                && target.getUUID().equals(event.sourceId()));
    }

    static Villager findVillager(MinecraftServer server, UUID id) {
        for (ServerLevel level : server.getAllLevels()) {
            Entity entity = level.getEntity(id);
            if (entity instanceof Villager villager) return villager;
        }
        return null;
    }

    private static AgentState stateFor(UUID id) {
        AgentState state = STATES.computeIfAbsent(id, AgentState::new);
        STORE.hydrate(state);
        return state;
    }

    private static void tickOwnedAction(ServerLevel level, Villager villager, AgentState state) {
        if (state.action == null) return;
        if (state.emergency != null && !state.action.emergency()) {
            ActionExecutor.abort(level, villager, state.action);
            state.action = null;
            if (state.mission != null) state.mission.resumeCurrent();
            state.lastOutcome = "mission action paused by emergency; mission preserved";
            return;
        }
        ActionExecutor.Outcome outcome;
        try {
            outcome = ActionExecutor.tick(level, villager, state.action);
        } catch (RuntimeException exception) {
            ActionExecutor.abort(level, villager, state.action);
            outcome = ActionExecutor.Outcome.failure("executor exception: "
                    + exception.getClass().getSimpleName() + ": " + exception.getMessage());
        }
        if (outcome == null) return;
        boolean emergencyAction = state.action.emergency();
        state.action = null;
        state.lastOutcome = outcome.evidence();
        if (emergencyAction) {
            VillagerMind.LOGGER.info("[AgentAction {}] EMERGENCY {} -> {}", villager.getUUID(),
                    outcome.success() ? "SUCCESS" : "FAILURE", truncate(outcome.evidence(), 320));
            resolveEmergency(state);
            state.nextDecisionTick = 0L;
            return;
        }
        finishMissionStep(level, villager, state, outcome);
    }

    private static void startEmergency(ServerLevel level, Villager villager, AgentState state) {
        VillagerMind.LOGGER.info("[AgentAction {}] EMERGENCY START {} target={} evidence={}", villager.getUUID(),
                state.emergency.type(), state.emergency.targetId(), truncate(state.emergency.evidence(), 240));
        announceEmergency(level, villager, state);
        ActionExecutor.StartResult start = ActionExecutor.startEmergency(level, villager, state.emergency);
        if (start.immediate() != null) {
            state.lastOutcome = start.immediate().evidence();
            resolveEmergency(state);
        } else {
            state.action = start.session();
        }
    }

    private static void startMissionStep(ServerLevel level, Villager villager, AgentState state) {
        AgentMission.Step step = state.mission.currentStep();
        if (step == null) return;
        state.mission.startCurrent(level.getGameTime());
        String announcementKey = state.mission.id() + ":" + step.id();
        if (!announcementKey.equals(state.lastAnnouncedStep) && step.action() != AgentMission.ActionType.SPEAK) {
            speak(level, villager, naturalStepMessage(state.mission, step));
            state.lastAnnouncedStep = announcementKey;
        }
        VillagerMind.LOGGER.info("[AgentAction {}] START mission={} step={} action={} purpose={} args={}",
                villager.getUUID(), state.mission.id(), step.id(), step.action(),
                truncate(step.purpose(), 200), truncate(step.arguments().toString(), 320));
        ActionExecutor.StartResult start = ActionExecutor.start(level, villager, state, step);
        if (start.immediate() != null) {
            finishMissionStep(level, villager, state, start.immediate());
        } else {
            state.action = start.session();
            debug(level, villager, "开始步骤 " + step.id() + "：" + step.purpose());
        }
    }

    private static void finishMissionStep(ServerLevel level, Villager villager, AgentState state,
                                          ActionExecutor.Outcome outcome) {
        AgentMission.Step step = state.mission == null ? null : state.mission.currentStep();
        if (state.mission == null || step == null) return;
        if (outcome.success()) {
            state.mission.succeedCurrent(outcome.evidence(), level.getGameTime());
            VillagerMind.LOGGER.info("[AgentAction {}] SUCCESS mission={} step={} evidence={}",
                    villager.getUUID(), state.mission.id(), step.id(), truncate(outcome.evidence(), 320));
            debug(level, villager, "步骤 " + step.id() + " 已验证：" + outcome.evidence());
            if (state.mission.isDone()) {
                state.addEvent(new AgentState.AgentEvent("mission-complete:" + state.mission.id(),
                        AgentState.EventType.MISSION_COMPLETE, 20, null,
                        outcome.evidence(), level.getGameTime(), level.getGameTime() + 200L));
                state.nextDecisionTick = level.getServer().getTickCount() + 40L;
                speak(level, villager, state.mission.completionMessage());
            }
        } else {
            state.mission.failCurrent(outcome.evidence(), level.getGameTime());
            VillagerMind.LOGGER.warn("[AgentAction {}] FAILURE mission={} step={} evidence={} blocked={}",
                    villager.getUUID(), state.mission.id(), step.id(), truncate(outcome.evidence(), 320),
                    state.mission.needsRevision());
            state.addEvent(new AgentState.AgentEvent("action-failure:" + step.id(),
                    AgentState.EventType.ACTION_FAILURE, 65, null, outcome.evidence(),
                    level.getGameTime(), level.getGameTime() + 400L));
            debug(level, villager, "步骤 " + step.id() + " 失败：" + outcome.evidence());
            state.nextDecisionTick = state.mission.needsRevision() ? 0L
                    : level.getServer().getTickCount() + 20L;
        }
    }

    private static void updateEmergency(ServerLevel level, Villager villager, AgentState state) {
        if (villager.isOnFire()) {
            state.emergency = new AgentState.EmergencyDirective(AgentState.EmergencyType.EXTINGUISH,
                    null, "Agent is on fire", level.getGameTime());
            return;
        }
        LivingEntity visibleThreat = level.getEntitiesOfClass(LivingEntity.class,
                        villager.getBoundingBox().inflate(10.0), entity -> isThreat(villager, entity)
                                && Math.abs(entity.getY() - villager.getY()) <= 4.0)
                .stream().min(Comparator.comparingDouble(villager::distanceToSqr)).orElse(null);
        if (visibleThreat != null) {
            AgentState.EmergencyType type = shouldStandAndFight(villager, visibleThreat)
                    ? AgentState.EmergencyType.FIGHT : AgentState.EmergencyType.FLEE;
            state.emergency = new AgentState.EmergencyDirective(type, visibleThreat.getUUID(),
                    "visible threat " + visibleThreat.getName().getString(), level.getGameTime());
            return;
        }
        AgentState.AgentEvent event = state.highestEvent(level.getGameTime());
        if (event == null || (event.type() != AgentState.EventType.ATTACKED
                && event.type() != AgentState.EventType.PLAYER_THREAT) || event.priority() < 55) {
            state.emergency = null;
            return;
        }
        Entity source = event.sourceId() == null ? null : level.getEntity(event.sourceId());
        if (!(source instanceof LivingEntity living) || !canPerceive(villager, living)) {
            state.emergency = null;
            return;
        }
        AgentState.EmergencyType type;
        if (shouldStandAndFight(villager, living)) type = AgentState.EmergencyType.FIGHT;
        else if (event.type() == AgentState.EventType.ATTACKED) type = AgentState.EmergencyType.FLEE;
        else type = AgentState.EmergencyType.INTERCEPT;
        state.emergency = new AgentState.EmergencyDirective(type, living.getUUID(), event.evidence(),
                level.getGameTime());
    }

    private static void resolveEmergency(AgentState state) {
        UUID target = state.emergency == null ? null : state.emergency.targetId();
        state.emergency = null;
        if (target != null) {
            state.events.removeIf(event -> target.equals(event.sourceId())
                    && (event.type() == AgentState.EventType.ATTACKED
                    || event.type() == AgentState.EventType.PLAYER_THREAT
                    || event.type() == AgentState.EventType.HOSTILE));
        }
    }

    private static boolean shouldStandAndFight(Villager villager, LivingEntity threat) {
        if (threat instanceof Creeper || villager.getHealth() < 16.0F || !canAttack(villager, threat)
                || villager.distanceToSqr(threat) > 3.5 * 3.5 || !hasMeleeWeapon(villager.getMainHandItem())) {
            return false;
        }
        boolean protectingSomeone = threat instanceof Mob mob && mob.getTarget() instanceof Villager protectedVillager
                && protectedVillager != villager && protectedVillager.distanceToSqr(villager) <= 8.0 * 8.0;
        return protectingSomeone || threat.getHealth() <= 8.0F;
    }

    private static String naturalStepMessage(AgentMission mission, AgentMission.Step step) {
        String proposed = truncate(step.publicMessage(), 160);
        String compact = proposed.replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", "");
        boolean statusLabel = proposed.matches(".*(?:进行中|处理中|收集中|前往中|制作中|观察中)[.…！!]*$")
                || proposed.contains("开始步骤") || proposed.contains("下一步决策")
                || proposed.contains("我的决定") || proposed.toLowerCase(Locale.ROOT).contains("step ")
                || proposed.matches(".*(?:已经|成功|完成|做好|造好|建好|放好|放下|摆好|找到|发现|捡到|拿到|生效了|解决了).*");
        if (compact.codePointCount(0, compact.length()) >= 8 && !statusLabel) return proposed;
        String purpose = truncate(step.purpose().replaceAll("[。.!！]+$", ""), 72);
        String objective = truncate(mission.objective().replaceAll("[。.!！]+$", ""), 72);
        return switch (step.action()) {
            case MOVE -> "我先去合适的位置把情况看准；接下来要做的是" + purpose + "。";
            case LOOK, OBSERVE -> "我得先把事实看清楚，免得凭想象乱来；现在重点确认" + purpose + "。";
            case BREAK_BLOCK, PICKUP_ITEM -> "这份材料有明确用途，我去" + purpose + "，为“" + objective + "”补上实际进展。";
            case CRAFT_ITEM, PLACE_BLOCK -> "材料不能只堆在手里，我接着" + purpose + "，把“" + objective + "”真正落到世界里。";
            case USE_ITEM -> "我会实际使用手里的物品来" + purpose + "，随后检查库存和身体状态是否真的变化。";
            case ATTACK_ENTITY -> "我不会无脑冲上去；现在必须" + purpose + "，确认有把握才动手。";
            case INSTALL_PATCH, INVOKE_PATCH -> "我准备把一个长期能力写进这个世界：" + purpose + "。完成后我会检查它是否真的生效。";
            case DELEGATE, REPORT -> "这件事适合协作推进：" + purpose + "。我会把责任和结果都说清楚。";
            case WAIT -> "现在贸然行动没有收益，我先等合适的时机，因为" + purpose + "。";
            case SPEAK -> proposed;
        };
    }

    private static boolean hasMeleeWeapon(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        String path = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        return path.contains("sword") || path.contains("axe") || path.contains("mace") || path.contains("trident");
    }

    private static void announceEmergency(ServerLevel level, Villager villager, AgentState state) {
        AgentState.EmergencyDirective directive = state.emergency;
        if (directive == null) return;
        String key = directive.type() + ":" + directive.targetId();
        long now = level.getGameTime();
        if (key.equals(state.lastEmergencyAnnouncement) && now - state.lastEmergencySpeechTick < 200L) return;
        Entity target = directive.targetId() == null ? null : level.getEntity(directive.targetId());
        String targetName = target == null ? "威胁" : target.getName().getString();
        String message = switch (directive.type()) {
            case FLEE -> "有" + targetName + "靠近，硬拼没有意义。我先拉开距离找掩护，安全后再处理它。";
            case FIGHT -> targetName + "已经逼到近前，而且有人正受威胁。我有装备，先挡住它！";
            case INTERCEPT -> "我看见这个威胁了。我先保持距离盯住它，别让它靠近村民。";
            case EXTINGUISH -> "着火了！我先灭火，其他事都往后放。";
        };
        speak(level, villager, message);
        state.lastEmergencyAnnouncement = key;
        state.lastEmergencySpeechTick = now;
    }

    private static void debug(ServerLevel level, Villager villager, String message) {
        VillagerMindState.Binding binding = VillagerMindState.get(villager.getUUID());
        if (binding == null || !binding.debugEnabled()) return;
        Component component = Component.literal("§8[Agent Debug/" + binding.displayName() + "] "
                + truncate(message, 300));
        for (Player player : level.players()) player.sendSystemMessage(component);
    }

    private static boolean mentions(String message, String displayName) {
        String normalized = message.toLowerCase(Locale.ROOT);
        String name = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT)
                .replaceFirst("^\\[agent]\\s*", "").strip();
        return !name.isBlank() && normalized.contains(name);
    }

    private static int sentiment(String message) {
        String normalized = message.toLowerCase(Locale.ROOT);
        int delta = 0;
        for (String value : STRONG_INSULTS) if (normalized.contains(value)) delta -= 18;
        for (String value : INSULTS) if (normalized.contains(value)) delta -= 6;
        for (String value : PRAISE) if (normalized.contains(value)) delta += 7;
        for (String value : APOLOGIES) if (normalized.contains(value)) delta += 10;
        for (String value : VILLAGE_THREATS) if (normalized.contains(value)) delta -= 20;
        return clamp(delta, -30, 20);
    }

    private static int threatSeverity(String message) {
        String normalized = message.toLowerCase(Locale.ROOT);
        if (contains(normalized, VILLAGE_THREATS)) return 2;
        if (contains(normalized, TAUNTS)) return 1;
        return 0;
    }

    private static boolean contains(String message, Set<String> values) {
        String normalized = message.toLowerCase(Locale.ROOT);
        return values.stream().anyMatch(normalized::contains);
    }

    private static UUID villagerId(Recipient recipient) {
        return recipient.villager.getUUID();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String truncate(String value, int max) {
        String safe = value == null ? "" : value.strip();
        return safe.length() <= max ? safe : safe.substring(0, max);
    }

    private record Recipient(Villager villager, VillagerMindState.Binding binding, AgentState state) {
    }
}
