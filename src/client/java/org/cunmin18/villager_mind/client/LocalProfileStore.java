package org.cunmin18.villager_mind.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import org.cunmin18.villager_mind.VillagerMind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Client-local credential store. Nothing here is copied into a Minecraft world save. */
public final class LocalProfileStore {
    private static final LocalProfileStore INSTANCE = new LocalProfileStore();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Path directory = FabricLoader.getInstance().getConfigDir().resolve("villager_mind");
    private final Path file = directory.resolve("profiles.json");
    private State state = new State(null, new ArrayList<>());
    private boolean loaded;

    private LocalProfileStore() {
    }

    public static LocalProfileStore get() {
        return INSTANCE;
    }

    public synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (Files.isRegularFile(file)) {
            try {
                State parsed = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), State.class);
                if (parsed != null && parsed.profiles != null) {
                    state = new State(parsed.selectedProfile, new ArrayList<>(parsed.profiles));
                }
            } catch (IOException | JsonParseException exception) {
                VillagerMind.LOGGER.error("Unable to load local profiles {}", file, exception);
            }
        }
        ensureProfile();
    }

    public synchronized List<Profile> profiles() {
        load();
        return List.copyOf(state.profiles);
    }

    public synchronized Profile selected() {
        load();
        return state.profiles.stream().filter(profile -> profile.id.equals(state.selectedProfile)).findFirst()
                .orElseGet(this::ensureProfile);
    }

    public synchronized Profile createProfile() {
        load();
        Profile profile = new Profile(UUID.randomUUID(), "新预设", "", "", "", true, false);
        state.profiles.add(profile);
        state = new State(profile.id, state.profiles);
        return profile;
    }

    public synchronized void select(UUID id) {
        load();
        if (state.profiles.stream().anyMatch(profile -> profile.id.equals(id))) {
            state = new State(id, state.profiles);
        }
    }

    public synchronized void upsert(Profile profile) {
        load();
        for (int i = 0; i < state.profiles.size(); i++) {
            if (state.profiles.get(i).id.equals(profile.id)) {
                state.profiles.set(i, profile.sanitized());
                state = new State(profile.id, state.profiles);
                return;
            }
        }
        state.profiles.add(profile.sanitized());
        state = new State(profile.id, state.profiles);
    }

    public synchronized void saveNow() throws IOException {
        load();
        Files.createDirectories(directory);
        Path temporary = directory.resolve("profiles.json.tmp");
        Files.writeString(temporary, GSON.toJson(state), StandardCharsets.UTF_8);
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public Path file() {
        return file;
    }

    private Profile ensureProfile() {
        if (state.profiles == null) {
            state = new State(null, new ArrayList<>());
        }
        if (state.profiles.isEmpty()) {
            Profile profile = new Profile(UUID.randomUUID(), "默认预设", "", "", "", true, false);
            state.profiles.add(profile);
            state = new State(profile.id, state.profiles);
            return profile;
        }
        Profile first = state.profiles.getFirst();
        if (state.selectedProfile == null || state.profiles.stream().noneMatch(profile -> profile.id.equals(state.selectedProfile))) {
            state = new State(first.id, state.profiles);
        }
        return first;
    }

    public record Profile(UUID id, String name, String endpoint, String apiKey, String model,
                          boolean chatEnabled, boolean debugEnabled) {
        public Profile sanitized() {
            return new Profile(
                    id == null ? UUID.randomUUID() : id,
                    trim(name, 128),
                    trim(endpoint, 2048),
                    trim(apiKey, 4096),
                    trim(model, 256),
                    chatEnabled,
                    debugEnabled
            );
        }

        private static String trim(String value, int max) {
            String safe = value == null ? "" : value.strip();
            return safe.length() <= max ? safe : safe.substring(0, max);
        }
    }

    private record State(UUID selectedProfile, ArrayList<Profile> profiles) {
    }
}
