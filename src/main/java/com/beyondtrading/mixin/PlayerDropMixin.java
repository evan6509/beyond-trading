package com.beyondtrading.mixin;

import com.beyondtrading.npc.schedule.VillageStorage;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A death drop deliberately has no vanilla Thrower. Preserve vanilla pickup rules. */
@Mixin(ServerPlayer.class)
abstract class PlayerDropMixin {
    @Inject(method = "drop(Lnet/minecraft/world/item/ItemStack;ZZ)Lnet/minecraft/world/entity/item/ItemEntity;",
        at = @At("RETURN"))
    private void beyondtrading$protectPlayerDrop(CallbackInfoReturnable<ItemEntity> callback) {
        if (callback.getReturnValue() != null) callback.getReturnValue().addTag(VillageStorage.PLAYER_DROP);
    }
}
