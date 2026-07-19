package org.cunmin18.villager_mind.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import org.cunmin18.villager_mind.client.screen.LlmSettingsScreen;
import org.cunmin18.villager_mind.network.VillagerMindPayloads;

public final class VillagerMindClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        LocalProfileStore.get().load();
        ClientTickEvents.END_CLIENT_TICK.register(client -> client.options.pauseOnLostFocus = false);
        AgentAutoTestHarness.initialize();
        ClientPlayNetworking.registerGlobalReceiver(VillagerMindPayloads.OpenSettings.TYPE, (payload, context) ->
                context.client().setScreen(new LlmSettingsScreen(payload.villagerId(), payload.displayName(),
                        payload.bound(), payload.chatEnabled(), payload.debugEnabled())));
        ClientPlayNetworking.registerGlobalReceiver(VillagerMindPayloads.BindingResult.TYPE, (payload, context) -> {
            AgentAutoTestHarness.onBindingResult(payload);
            if (context.client().screen instanceof LlmSettingsScreen screen) {
                screen.onBindingResult(payload.success(), payload.bindingActive(), payload.message());
            }
        });
    }
}
