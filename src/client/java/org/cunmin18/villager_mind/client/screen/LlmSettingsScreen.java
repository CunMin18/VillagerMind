package org.cunmin18.villager_mind.client.screen;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.cunmin18.villager_mind.client.LocalProfileStore;
import org.cunmin18.villager_mind.network.VillagerMindPayloads;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** Local-first settings screen with debounced real-time profile persistence. */
public final class LlmSettingsScreen extends Screen {
    private final UUID villagerId;
    private final LocalProfileStore store = LocalProfileStore.get();
    private String displayName;
    private boolean bound;
    private boolean chatEnabled;
    private boolean debugEnabled;
    private UUID profileId;
    private EditBox profileNameBox;
    private EditBox endpointBox;
    private EditBox apiKeyBox;
    private EditBox modelBox;
    private EditBox displayNameBox;
    private StringWidget profileLabel;
    private StringWidget statusLabel;
    private Button chatButton;
    private Button debugButton;
    private int saveDebounce = -1;
    private boolean applyingProfile;

    public LlmSettingsScreen(UUID villagerId, String displayName, boolean bound,
                             boolean chatEnabled, boolean debugEnabled) {
        super(Component.literal("VillagerMind · Agent 配置"));
        this.villagerId = villagerId;
        this.displayName = displayName;
        this.bound = bound;
        this.chatEnabled = chatEnabled;
        this.debugEnabled = debugEnabled;
        LocalProfileStore.Profile selected = store.selected();
        this.profileId = selected.id();
        this.chatEnabled = selected.chatEnabled() || chatEnabled;
        this.debugEnabled = selected.debugEnabled() || debugEnabled;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        int left = width / 2 - 160;
        addRenderableWidget(new StringWidget(left, 14, 320, 18,
                Component.literal("VillagerMind 26.1 · 本地预设 / 安全 WorldPatch"), font));

        addRenderableWidget(Button.builder(Component.literal("◀"), button -> selectRelative(-1))
                .bounds(left, 38, 38, 20).build());
        profileLabel = addRenderableWidget(new StringWidget(left + 44, 38, 188, 20, Component.empty(), font));
        addRenderableWidget(Button.builder(Component.literal("▶"), button -> selectRelative(1))
                .bounds(left + 238, 38, 38, 20).build());
        addRenderableWidget(Button.builder(Component.literal("新建"), button -> createProfile())
                .bounds(left + 282, 38, 38, 20).build());

        profileNameBox = edit(left, 66, 320, 20, "预设名称", 128);
        endpointBox = edit(left, 92, 320, 20, "Endpoint，例如 https://api.openai.com", 2048);
        apiKeyBox = edit(left, 118, 320, 20, "API Key（仅保存到本机 config）", 4096);
        modelBox = edit(left, 144, 320, 20, "Model，例如 gpt-5.4-mini", 256);
        displayNameBox = edit(left, 170, 320, 20, "村民显示名称", 64);

        addRenderableWidget(Button.builder(Component.literal("立即保存预设"), button -> flushProfile(false))
                .bounds(left, 202, 104, 20).build());
        addRenderableWidget(Button.builder(Component.literal("绑定 Agent"), button -> bind())
                .bounds(left + 108, 202, 104, 20).build());
        addRenderableWidget(Button.builder(Component.literal("恢复原版"), button -> restoreVanilla())
                .bounds(left + 216, 202, 104, 20).build());

        chatButton = addRenderableWidget(Button.builder(chatLabel(), button -> {
            chatEnabled = !chatEnabled;
            button.setMessage(chatLabel());
            markDirty();
        }).bounds(left, 228, 104, 20).build());
        debugButton = addRenderableWidget(Button.builder(debugLabel(), button -> {
            debugEnabled = !debugEnabled;
            button.setMessage(debugLabel());
            markDirty();
        }).bounds(left + 108, 228, 104, 20).build());
        addRenderableWidget(Button.builder(Component.literal("完成"), button -> onClose())
                .bounds(left + 216, 228, 104, 20).build());

        statusLabel = addRenderableWidget(new StringWidget(left, 254, 320, 18,
                Component.literal(bound ? "当前村民已绑定 Agent" : "当前村民尚未绑定"), font));
        addRenderableWidget(new StringWidget(left, 274, 320, 18,
                Component.literal("预设文件：" + store.file()), font).setMaxWidth(320));

        applyProfile(store.selected());
        displayNameBox.setValue(displayName);
        installResponders();
    }

    @Override
    public void tick() {
        if (saveDebounce > 0 && --saveDebounce == 0) {
            flushProfile(true);
        }
    }

    @Override
    public void onClose() {
        flushProfile(true);
        super.onClose();
    }

    public void onBindingResult(boolean success, boolean bindingActive, String message) {
        bound = bindingActive;
        setStatus(message);
    }

    private EditBox edit(int x, int y, int width, int height, String hint, int maxLength) {
        EditBox box = new EditBox(font, x, y, width, height, Component.literal(hint));
        box.setHint(Component.literal(hint));
        box.setMaxLength(maxLength);
        return addRenderableWidget(box);
    }

    private void installResponders() {
        profileNameBox.setResponder(value -> markDirty());
        endpointBox.setResponder(value -> markDirty());
        apiKeyBox.setResponder(value -> markDirty());
        modelBox.setResponder(value -> markDirty());
    }

    private void markDirty() {
        if (!applyingProfile) {
            saveDebounce = 20;
            setStatus("字段已修改，1 秒后自动原子保存…");
        }
    }

    private void flushProfile(boolean silent) {
        if (profileNameBox == null) {
            return;
        }
        LocalProfileStore.Profile profile = new LocalProfileStore.Profile(
                profileId,
                profileNameBox.getValue(),
                endpointBox.getValue(),
                apiKeyBox.getValue(),
                modelBox.getValue(),
                chatEnabled,
                debugEnabled
        );
        store.upsert(profile);
        try {
            store.saveNow();
            saveDebounce = -1;
            updateProfileLabel();
            if (!silent) {
                setStatus("预设已实时保存到 " + store.file());
            }
        } catch (IOException exception) {
            setStatus("保存失败：" + exception.getMessage());
        }
    }

    private void bind() {
        flushProfile(true);
        String endpoint = endpointBox.getValue().strip();
        String apiKey = apiKeyBox.getValue().strip();
        String model = modelBox.getValue().strip();
        if (endpoint.isBlank() || apiKey.isBlank() || model.isBlank()) {
            setStatus("Endpoint、API Key、Model 均不能为空");
            return;
        }
        displayName = displayNameBox.getValue().strip();
        ClientPlayNetworking.send(new VillagerMindPayloads.BindAgent(
                villagerId, endpoint, apiKey, model, displayName, chatEnabled, debugEnabled, false));
        setStatus("绑定请求已发送…");
    }

    private void restoreVanilla() {
        ClientPlayNetworking.send(new VillagerMindPayloads.BindAgent(
                villagerId, "", "", "", displayNameBox.getValue(), false, false, true));
        bound = false;
        setStatus("正在解除 Agent 绑定…");
    }

    private void createProfile() {
        flushProfile(true);
        applyProfile(store.createProfile());
        flushProfile(false);
    }

    private void selectRelative(int offset) {
        flushProfile(true);
        List<LocalProfileStore.Profile> profiles = store.profiles();
        if (profiles.isEmpty()) {
            return;
        }
        int current = 0;
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).id().equals(profileId)) {
                current = i;
                break;
            }
        }
        int next = Math.floorMod(current + offset, profiles.size());
        LocalProfileStore.Profile profile = profiles.get(next);
        store.select(profile.id());
        applyProfile(profile);
        flushProfile(true);
    }

    private void applyProfile(LocalProfileStore.Profile profile) {
        applyingProfile = true;
        profileId = profile.id();
        chatEnabled = profile.chatEnabled();
        debugEnabled = profile.debugEnabled();
        if (profileNameBox != null) {
            profileNameBox.setValue(profile.name());
            endpointBox.setValue(profile.endpoint());
            apiKeyBox.setValue(profile.apiKey());
            modelBox.setValue(profile.model());
            chatButton.setMessage(chatLabel());
            debugButton.setMessage(debugLabel());
            updateProfileLabel();
        }
        applyingProfile = false;
    }

    private void updateProfileLabel() {
        if (profileLabel != null) {
            profileLabel.setMessage(Component.literal("预设：" + profileNameBox.getValue()));
            profileLabel.setMaxWidth(188);
        }
    }

    private Component chatLabel() {
        return Component.literal("聊天：" + (chatEnabled ? "开" : "关"));
    }

    private Component debugLabel() {
        return Component.literal("Debug：" + (debugEnabled ? "开" : "关"));
    }

    private void setStatus(String message) {
        if (statusLabel != null) {
            statusLabel.setMessage(Component.literal(message));
            statusLabel.setMaxWidth(320);
        }
    }
}
