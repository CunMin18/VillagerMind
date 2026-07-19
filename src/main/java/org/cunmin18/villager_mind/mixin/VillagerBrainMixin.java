package org.cunmin18.villager_mind.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.npc.villager.Villager;
import org.cunmin18.villager_mind.data.VillagerMindState;
import org.cunmin18.villager_mind.runtime.AgentRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A bound Agent owns its schedule continuously. Body ticks, navigation and controls remain active,
 * while vanilla work, gossip, wandering and breeding tasks may no longer retake the body between plans.
 */
@Mixin(Villager.class)
abstract class VillagerBrainMixin {
    @Redirect(method = "customServerAiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/Brain;tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V"))
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void villagerMind$agentBrainArbitration(Brain brain, ServerLevel level, LivingEntity entity) {
        Villager villager = (Villager) (Object) this;
        if (!AgentRuntime.shouldSuppressVanillaBrain(level, villager)) {
            brain.tick(level, entity);
        }
    }

    /** Bound Agents may never be converted into witches by lightning, regardless of its source. */
    @Inject(method = "thunderHit", at = @At("HEAD"), cancellable = true)
    private void villagerMind$protectAgentIdentity(ServerLevel level, LightningBolt lightningBolt, CallbackInfo ci) {
        Villager villager = (Villager) (Object) this;
        if (VillagerMindState.get(villager.getUUID()) != null) {
            ci.cancel();
        }
    }
}
