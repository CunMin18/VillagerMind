package org.cunmin18.villager_mind.worldpatch;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;

import java.util.List;
import java.util.Set;

/**
 * Consequence-aware Minecraft rules that WorldPatch code must obey before execution.
 * This is deliberately separate from prompt wording: model confidence cannot override game mechanics.
 */
final class MinecraftMechanicsPolicy {
    private MinecraftMechanicsPolicy() {
    }

    static String validateAction(JsonObject action) {
        String type = string(action, "type", "");
        if ("set_weather".equals(type) && "thunder".equals(string(action, "weather", ""))) {
            return "禁止制造真实雷暴：闪电会把村民转化为女巫，直接违背保护村民物种的终极目标";
        }
        if ("strike_lightning".equals(type)
                && !"nearby_hostiles".equals(string(action, "target", ""))) {
            return "strike_lightning 只能使用 nearby_hostiles；真实村民和玩家不得成为雷击目标";
        }
        if (Set.of("damage_entities", "strike_lightning").contains(type)
                && !"nearby_hostiles".equals(string(action, "target", ""))) {
            return type + " 只能以 nearby_hostiles 为目标，禁止伤害村民物种";
        }
        return "";
    }

    /** Visual-only bolts plus direct hostile-only magic damage: no fire and no villager-to-witch conversion. */
    static boolean executeSafeLightning(ServerLevel level, Entity actor, List<LivingEntity> targets,
                                        int maximum, float damage) {
        int affected = 0;
        for (LivingEntity target : targets) {
            if (affected >= maximum || !target.isAlive()) break;
            var bolt = EntityType.LIGHTNING_BOLT.spawn(level, target.blockPosition(), EntitySpawnReason.TRIGGERED);
            if (bolt == null) continue;
            bolt.setVisualOnly(true);
            target.hurtServer(level, actor instanceof LivingEntity living
                    ? level.damageSources().mobAttack(living) : level.damageSources().magic(), damage);
            affected++;
        }
        return affected > 0;
    }

    private static String string(JsonObject object, String key, String fallback) {
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() ? fallback : element.getAsString();
    }
}
