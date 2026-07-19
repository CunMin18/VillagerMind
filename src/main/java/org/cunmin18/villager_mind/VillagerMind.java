package org.cunmin18.villager_mind;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import org.cunmin18.villager_mind.data.VillagerMindState;
import org.cunmin18.villager_mind.item.LlmHandleItem;
import org.cunmin18.villager_mind.item.ProgrammableItem;
import org.cunmin18.villager_mind.network.VillagerMindPayloads;
import org.cunmin18.villager_mind.runtime.AgentRuntime;
import org.cunmin18.villager_mind.worldpatch.WorldPatchEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Function;

public final class VillagerMind implements ModInitializer {
    public static final String MOD_ID = "villager_mind";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static final Item LLM_HANDLE = registerItem("llm_handle", LlmHandleItem::new);
    public static final Item PROGRAMMABLE_ITEM = registerItem("programmable_item", ProgrammableItem::new);

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        registerPayloads();
        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.TOOLS_AND_UTILITIES)
                .register(output -> output.accept(LLM_HANDLE));
        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.INGREDIENTS)
                .register(output -> output.accept(PROGRAMMABLE_ITEM));

        UseEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!(entity instanceof Villager villager) || !player.getItemInHand(hand).is(LLM_HANDLE)) {
                return InteractionResult.PASS;
            }
            if (player instanceof ServerPlayer serverPlayer) {
                openSettings(serverPlayer, villager);
                return InteractionResult.SUCCESS_SERVER;
            }
            return InteractionResult.SUCCESS;
        });

        ServerPlayNetworking.registerGlobalReceiver(VillagerMindPayloads.BindAgent.TYPE,
                (payload, context) -> bindAgent(context.player(), payload));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            if (!"1".equals(System.getenv("VILLAGER_MIND_AUTOTEST"))) return;
            double x = environmentDouble("VILLAGER_MIND_AUTOTEST_X", 888.5);
            double y = environmentDouble("VILLAGER_MIND_AUTOTEST_Y", 70.0);
            double z = environmentDouble("VILLAGER_MIND_AUTOTEST_Z", 833.5);
            server.execute(() -> {
                handler.player.teleportTo(x, y, z);
                LOGGER.info("[AgentAutoTest] teleported test player to {},{},{}", x, y, z);
            });
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) ->
                AgentRuntime.onPlayerChat(sender, message.signedContent()));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            WorldPatchEngine.get().attachServer(server);
            AgentRuntime.onServerStarted(server);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            AgentRuntime.onServerStopped(server);
            WorldPatchEngine.get().detachServer(server);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            AgentRuntime.tick(server);
            WorldPatchEngine.get().tick(server);
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damage, blocked) -> {
            if (entity instanceof Villager villager) {
                AgentRuntime.onHurt(villager, source.getEntity(), damage);
                WorldPatchEngine.get().fireVillagerHurt(villager);
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof Villager villager) {
                WorldPatchEngine.get().fireVillagerDeath(villager);
                AgentRuntime.onDeath(villager);
                VillagerMindState.remove(villager.getUUID());
            }
        });

        LOGGER.info("VillagerMind 26.1 initialized: AgentRuntime v2 + WorldPatch v2");
    }

    public static void openSettings(ServerPlayer player, Villager villager) {
        VillagerMindState.Binding binding = VillagerMindState.get(villager.getUUID());
        ServerPlayNetworking.send(player, new VillagerMindPayloads.OpenSettings(
                villager.getUUID(),
                binding == null || binding.displayName().isBlank()
                        ? normalizeDisplayName(villager.getName().getString()) : binding.displayName(),
                binding != null,
                binding != null && binding.chatEnabled(),
                binding != null && binding.debugEnabled()
        ));
    }

    private static void bindAgent(ServerPlayer player, VillagerMindPayloads.BindAgent payload) {
        Entity entity = player.level().getEntity(payload.villagerId());
        boolean autoTest = "1".equals(System.getenv("VILLAGER_MIND_AUTOTEST"));
        if (!(entity instanceof Villager villager) || (!autoTest && player.distanceToSqr(villager) > 64.0)) {
            result(player, false, VillagerMindState.get(payload.villagerId()) != null, "绑定失败：村民不存在或距离超过 8 格");
            return;
        }
        if (payload.restoreVanilla()) {
            AgentRuntime.reset(player.level(), villager);
            VillagerMindState.remove(villager.getUUID());
            String restoredName = normalizeDisplayName(villager.getName().getString());
            if (!restoredName.isBlank()) villager.setCustomName(Component.literal(restoredName));
            villager.setCustomNameVisible(false);
            result(player, true, false, "已解除 Agent 绑定；原版村民 Brain 从未被移除");
            return;
        }
        String endpoint = payload.endpoint().strip();
        String apiKey = payload.apiKey().strip();
        String model = payload.model().strip();
        if (endpoint.isBlank() || apiKey.isBlank() || model.isBlank()) {
            result(player, false, VillagerMindState.get(villager.getUUID()) != null, "绑定失败：Endpoint、API Key、Model 均不能为空");
            return;
        }
        if (!(endpoint.startsWith("https://") || endpoint.startsWith("http://127.0.0.1") || endpoint.startsWith("http://localhost"))) {
            result(player, false, VillagerMindState.get(villager.getUUID()) != null, "绑定失败：远程 Endpoint 必须使用 HTTPS（本机 localhost 除外）");
            return;
        }
        String displayName = normalizeDisplayName(payload.displayName());
        if (displayName.isBlank()) {
            displayName = normalizeDisplayName(villager.getName().getString());
        }
        if (displayName.isBlank()) displayName = "村民";
        displayName = displayName.substring(0, Math.min(64, displayName.length()));
        AgentRuntime.reset(player.level(), villager);
        VillagerMindState.put(villager.getUUID(), new VillagerMindState.Binding(
                endpoint, apiKey, model, payload.chatEnabled(), payload.debugEnabled(), displayName));
        villager.setCustomName(Component.literal("[Agent] " + displayName));
        villager.setCustomNameVisible(true);
        AgentRuntime.onBound(player.level(), villager);
        WorldPatchEngine.get().fireAgentBound(player.level(), villager);
        result(player, true, true, "Agent v2 已绑定：完整任务规划、单一动作所有权、公共协作与 WorldPatch v2 已启用");
    }

    private static void result(ServerPlayer player, boolean success, boolean bindingActive, String message) {
        ServerPlayNetworking.send(player, new VillagerMindPayloads.BindingResult(success, bindingActive, message));
        player.sendSystemMessage(Component.literal((success ? "§a" : "§c") + "[VillagerMind] " + message));
    }

    private static String normalizeDisplayName(String value) {
        String result = value == null ? "" : value.strip();
        while (result.regionMatches(true, 0, "[Agent]", 0, "[Agent]".length())) {
            result = result.substring("[Agent]".length()).strip();
        }
        return result;
    }

    private static double environmentDouble(String name, double fallback) {
        try {
            String value = System.getenv(name);
            return value == null || value.isBlank() ? fallback : Double.parseDouble(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void registerPayloads() {
        PayloadTypeRegistry.clientboundPlay().register(VillagerMindPayloads.OpenSettings.TYPE, VillagerMindPayloads.OpenSettings.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(VillagerMindPayloads.BindingResult.TYPE, VillagerMindPayloads.BindingResult.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(VillagerMindPayloads.BindAgent.TYPE, VillagerMindPayloads.BindAgent.CODEC);
    }

    private static <T extends Item> T registerItem(String path, Function<Item.Properties, T> factory) {
        Identifier identifier = id(path);
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, identifier);
        T item = factory.apply(new Item.Properties().setId(key).stacksTo(1));
        return Registry.register(BuiltInRegistries.ITEM, key, item);
    }
}
