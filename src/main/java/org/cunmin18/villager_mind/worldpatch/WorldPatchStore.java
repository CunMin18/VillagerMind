package org.cunmin18.villager_mind.worldpatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import org.cunmin18.villager_mind.VillagerMind;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

final class WorldPatchStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type PATCH_MAP = new TypeToken<LinkedHashMap<String, WorldPatchDefinition>>() { }.getType();
    private final Path file;

    WorldPatchStore(Path file) {
        this.file = file;
    }

    synchronized Map<String, WorldPatchDefinition> load() {
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, WorldPatchDefinition> result = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), PATCH_MAP);
            return result == null ? new LinkedHashMap<>() : new LinkedHashMap<>(result);
        } catch (IOException | JsonParseException exception) {
            VillagerMind.LOGGER.error("Unable to load WorldPatch store {}", file, exception);
            return new LinkedHashMap<>();
        }
    }

    synchronized void save(Map<String, WorldPatchDefinition> patches) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, GSON.toJson(patches, PATCH_MAP), StandardCharsets.UTF_8);
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
