package com.beyondtrading.mixin;

import com.beyondtrading.npc.schedule.VillageStorage;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A protected drop may merge into a different entity after the pickup delay. */
@Mixin(ItemEntity.class)
abstract class ItemMergeMixin {
    @Inject(method = "merge(Lnet/minecraft/world/entity/item/ItemEntity;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/item/ItemEntity;Lnet/minecraft/world/item/ItemStack;)V",
        at = @At("HEAD"))
    private static void beyondtrading$protectMergedDrop(ItemEntity destination, ItemStack into,
            ItemEntity source, ItemStack from, CallbackInfo callback) {
        if (source.entityTags().contains(VillageStorage.PLAYER_DROP)) destination.addTag(VillageStorage.PLAYER_DROP);
    }
}
