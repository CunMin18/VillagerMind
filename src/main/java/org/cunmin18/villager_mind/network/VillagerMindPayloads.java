package org.cunmin18.villager_mind.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.cunmin18.villager_mind.VillagerMind;

import java.util.UUID;

public final class VillagerMindPayloads {
    private VillagerMindPayloads() {
    }

    public record OpenSettings(UUID villagerId, String displayName, boolean bound,
                               boolean chatEnabled, boolean debugEnabled)
            implements CustomPacketPayload {
        public static final Type<OpenSettings> TYPE = new Type<>(VillagerMind.id("open_settings"));
        public static final StreamCodec<RegistryFriendlyByteBuf, OpenSettings> CODEC = StreamCodec.of(
                (buffer, payload) -> {
                    buffer.writeUUID(payload.villagerId);
                    buffer.writeUtf(payload.displayName, 64);
                    buffer.writeBoolean(payload.bound);
                    buffer.writeBoolean(payload.chatEnabled);
                    buffer.writeBoolean(payload.debugEnabled);
                },
                buffer -> new OpenSettings(buffer.readUUID(), buffer.readUtf(64), buffer.readBoolean(),
                        buffer.readBoolean(), buffer.readBoolean())
        );

        @Override
        public Type<OpenSettings> type() {
            return TYPE;
        }
    }

    public record BindAgent(UUID villagerId, String endpoint, String apiKey, String model,
                            String displayName, boolean chatEnabled, boolean debugEnabled, boolean restoreVanilla)
            implements CustomPacketPayload {
        public static final Type<BindAgent> TYPE = new Type<>(VillagerMind.id("bind_agent"));
        public static final StreamCodec<RegistryFriendlyByteBuf, BindAgent> CODEC = StreamCodec.of(
                (buffer, payload) -> {
                    buffer.writeUUID(payload.villagerId);
                    buffer.writeUtf(payload.endpoint, 2048);
                    buffer.writeUtf(payload.apiKey, 4096);
                    buffer.writeUtf(payload.model, 256);
                    buffer.writeUtf(payload.displayName, 64);
                    buffer.writeBoolean(payload.chatEnabled);
                    buffer.writeBoolean(payload.debugEnabled);
                    buffer.writeBoolean(payload.restoreVanilla);
                },
                buffer -> new BindAgent(buffer.readUUID(), buffer.readUtf(2048), buffer.readUtf(4096),
                        buffer.readUtf(256), buffer.readUtf(64), buffer.readBoolean(),
                        buffer.readBoolean(), buffer.readBoolean())
        );

        @Override
        public Type<BindAgent> type() {
            return TYPE;
        }
    }

    public record BindingResult(boolean success, boolean bindingActive, String message) implements CustomPacketPayload {
        public static final Type<BindingResult> TYPE = new Type<>(VillagerMind.id("binding_result"));
        public static final StreamCodec<RegistryFriendlyByteBuf, BindingResult> CODEC = StreamCodec.of(
                (buffer, payload) -> {
                    buffer.writeBoolean(payload.success);
                    buffer.writeBoolean(payload.bindingActive);
                    buffer.writeUtf(payload.message, 512);
                },
                buffer -> new BindingResult(buffer.readBoolean(), buffer.readBoolean(), buffer.readUtf(512))
        );

        @Override
        public Type<BindingResult> type() {
            return TYPE;
        }
    }
}
