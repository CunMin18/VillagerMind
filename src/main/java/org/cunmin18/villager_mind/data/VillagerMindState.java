package org.cunmin18.villager_mind.data;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime-only agent bindings.
 *
 * <p>Credentials deliberately do not live in world saved data. Client profiles are stored in the
 * Fabric config directory and a selected profile is sent only when a player binds a villager.</p>
 */
public final class VillagerMindState {
    private static final Map<UUID, Binding> BINDINGS = new ConcurrentHashMap<>();

    private VillagerMindState() {
    }

    public static Binding get(UUID villagerId) {
        return BINDINGS.get(villagerId);
    }

    public static void put(UUID villagerId, Binding binding) {
        BINDINGS.put(villagerId, binding);
    }

    public static void remove(UUID villagerId) {
        BINDINGS.remove(villagerId);
    }

    public static Collection<Map.Entry<UUID, Binding>> bindings() {
        return ListSnapshot.copyOf(BINDINGS);
    }

    public record Binding(String endpoint, String apiKey, String model,
                          boolean chatEnabled, boolean debugEnabled, String displayName) {
        public Binding {
            endpoint = endpoint == null ? "" : endpoint.trim();
            apiKey = apiKey == null ? "" : apiKey.trim();
            model = model == null ? "" : model.trim();
            displayName = displayName == null ? "" : displayName.trim();
        }
    }

    private static final class ListSnapshot {
        private ListSnapshot() {
        }

        static <K, V> Collection<Map.Entry<K, V>> copyOf(Map<K, V> map) {
            return map.entrySet().stream()
                    .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
                    .toList();
        }
    }
}
