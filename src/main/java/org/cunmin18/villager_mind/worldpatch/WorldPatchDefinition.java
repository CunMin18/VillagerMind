package org.cunmin18.villager_mind.worldpatch;

import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;

import java.util.List;

/** WorldPatch v2 public program document. Unknown triggers, conditions and actions are rejected. */
public record WorldPatchDefinition(
        @SerializedName("schema_version") int schemaVersion,
        String id,
        String goal,
        boolean enabled,
        List<Trigger> triggers,
        List<JsonObject> conditions,
        List<JsonObject> actions
) {
    public record Trigger(String type, int interval, String event) {
    }
}
