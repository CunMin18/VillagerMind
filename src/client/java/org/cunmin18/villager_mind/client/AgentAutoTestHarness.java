package org.cunmin18.villager_mind.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.network.VillagerMindPayloads;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Opt-in development harness. It never runs during ordinary play; enable with
 * VILLAGER_MIND_AUTOTEST=1 to bind named villagers to the selected local profile.
 */
final class AgentAutoTestHarness {
    private static final boolean ENABLED = "1".equals(System.getenv("VILLAGER_MIND_AUTOTEST"));
    private static final String TEST_REQUEST = System.getenv().getOrDefault("VILLAGER_MIND_AUTOTEST_REQUEST", "").strip();
    private static final boolean SAFE_WORLD = "1".equals(System.getenv("VILLAGER_MIND_AUTOTEST_SAFE"));
    private static final Set<String> TARGET_NAMES = targets();
    private static final Set<UUID> SUBMITTED = new LinkedHashSet<>();
    private static int ticks;
    private static boolean profileErrorLogged;
    private static boolean requestSent;
    private static boolean safeWorldPrepared;
    private static Object lastLevel;

    private AgentAutoTestHarness() {
    }

    static void initialize() {
        if (!ENABLED) return;
        LocalProfileStore.get().load();
        VillagerMind.LOGGER.info("[AgentAutoTest] enabled; targets={} selected_profile={}",
                TARGET_NAMES, LocalProfileStore.get().selected().name());
        ClientTickEvents.END_CLIENT_TICK.register(AgentAutoTestHarness::tick);
    }

    static void onBindingResult(VillagerMindPayloads.BindingResult result) {
        if (!ENABLED) return;
        VillagerMind.LOGGER.info("[AgentAutoTest] binding result success={} active={} message={}",
                result.success(), result.bindingActive(), result.message());
    }

    private static void tick(Minecraft client) {
        client.options.pauseOnLostFocus = false;
        if (client.level == null || client.player == null) {
            ticks = 0;
            SUBMITTED.clear();
            requestSent = false;
            safeWorldPrepared = false;
            lastLevel = null;
            return;
        }
        if (lastLevel != client.level) {
            lastLevel = client.level;
            ticks = 0;
            SUBMITTED.clear();
            requestSent = false;
            safeWorldPrepared = false;
            VillagerMind.LOGGER.info("[AgentAutoTest] world loaded; waiting for entity tracking");
        }
        if (++ticks < 40 || ticks % 20 != 0) return;
        LocalProfileStore.Profile profile = selectedProfile();
        if (profile == null) return;
        for (Entity entity : client.level.entitiesForRendering()) {
            if (!(entity instanceof Villager villager) || !villager.isAlive()) continue;
            String name = normalize(villager.getName().getString());
            if (!TARGET_NAMES.contains(name) || SUBMITTED.contains(villager.getUUID())) continue;
            SUBMITTED.add(villager.getUUID());
            ClientPlayNetworking.send(new VillagerMindPayloads.BindAgent(
                    villager.getUUID(), profile.endpoint(), profile.apiKey(), profile.model(), name,
                    profile.chatEnabled(), true, false));
            VillagerMind.LOGGER.info("[AgentAutoTest] submitted bind name={} uuid={} profile={} distance={}",
                    name, villager.getUUID(), profile.name(), String.format(Locale.ROOT, "%.1f", Math.sqrt(
                            client.player.distanceToSqr(villager))));
        }
        if (SAFE_WORLD && !safeWorldPrepared && ticks >= 80) {
            client.getConnection().sendCommand("time set day");
            client.getConnection().sendCommand("weather clear");
            for (String type : new String[]{"zombie", "zombie_villager", "skeleton", "stray", "husk",
                    "drowned", "creeper", "spider", "cave_spider", "witch", "pillager", "vindicator",
                    "ravager", "phantom"}) {
                client.getConnection().sendCommand("kill @e[type=minecraft:" + type + ",distance=..48]");
            }
            safeWorldPrepared = true;
            VillagerMind.LOGGER.info("[AgentAutoTest] prepared safe daylight test area");
        }
        if (!requestSent && !TEST_REQUEST.isBlank() && ticks >= 120 && SUBMITTED.size() >= TARGET_NAMES.size()) {
            String target = TARGET_NAMES.stream().filter(name -> name.endsWith("A")).findFirst()
                    .orElseGet(() -> TARGET_NAMES.stream().findFirst().orElse("Agent"));
            String message = target + ", " + TEST_REQUEST;
            if (message.length() > 250) message = message.substring(0, 250);
            client.getConnection().sendChat(message);
            requestSent = true;
            VillagerMind.LOGGER.info("[AgentAutoTest] sent targeted player request to {}: {}", target, TEST_REQUEST);
        }
        if (ticks == 600) {
            TARGET_NAMES.stream().filter(target -> SUBMITTED.stream().noneMatch(id ->
                    client.level.getEntity(id) instanceof Villager villager
                            && target.equals(normalize(villager.getName().getString()))))
                    .forEach(target -> VillagerMind.LOGGER.warn(
                            "[AgentAutoTest] target {} was not found among loaded villagers", target));
        }
    }

    private static LocalProfileStore.Profile selectedProfile() {
        LocalProfileStore.Profile profile = LocalProfileStore.get().selected();
        if (profile.endpoint().isBlank() || profile.apiKey().isBlank() || profile.model().isBlank()) {
            if (!profileErrorLogged) {
                profileErrorLogged = true;
                VillagerMind.LOGGER.error("[AgentAutoTest] selected profile '{}' is incomplete; endpoint/key/model required",
                        profile.name());
            }
            return null;
        }
        return profile;
    }

    private static Set<String> targets() {
        String raw = System.getenv().getOrDefault("VILLAGER_MIND_AUTOTEST_NAMES", "豆包A,豆包B");
        Set<String> values = new LinkedHashSet<>();
        Arrays.stream(raw.split(","))
                .map(AgentAutoTestHarness::normalize)
                .filter(value -> !value.isBlank())
                .forEach(values::add);
        return Set.copyOf(values);
    }

    private static String normalize(String value) {
        String result = value == null ? "" : value.strip();
        while (result.regionMatches(true, 0, "[Agent]", 0, "[Agent]".length())) {
            result = result.substring("[Agent]".length()).strip();
        }
        return result;
    }
}
