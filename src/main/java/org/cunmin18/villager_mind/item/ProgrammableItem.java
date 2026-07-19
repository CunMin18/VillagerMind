package org.cunmin18.villager_mind.item;

import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.Level;
import org.cunmin18.villager_mind.VillagerMind;
import org.cunmin18.villager_mind.worldpatch.WorldPatchEngine;

import java.util.List;

/**
 * A registry-safe carrier for runtime-defined items. Minecraft registries freeze after startup,
 * so a patch id in CUSTOM_DATA supplies the hot-reloadable behavior while the real item id remains stable.
 */
public final class ProgrammableItem extends Item {
    private static final String PATCH_ID = "villager_mind_patch";

    public ProgrammableItem(Properties properties) {
        super(properties);
    }

    public static ItemStack createStack(String patchId, String name, String description) {
        ItemStack stack = new ItemStack(VillagerMind.PROGRAMMABLE_ITEM);
        CompoundTag tag = new CompoundTag();
        tag.putString(PATCH_ID, patchId);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name == null || name.isBlank() ? patchId : name));
        if (description != null && !description.isBlank()) {
            stack.set(DataComponents.LORE, new ItemLore(List.of(Component.literal(description))));
        }
        return stack;
    }

    public static String patchId(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data == null ? "" : data.copyTag().getStringOr(PATCH_ID, "");
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        if (level instanceof ServerLevel serverLevel) {
            String patchId = patchId(player.getItemInHand(hand));
            if (!patchId.isBlank()) {
                WorldPatchEngine.get().fireProgrammableItem(serverLevel, player, patchId);
                return InteractionResult.SUCCESS_SERVER;
            }
        }
        return InteractionResult.SUCCESS;
    }
}
