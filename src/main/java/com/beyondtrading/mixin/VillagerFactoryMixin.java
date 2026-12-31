package com.beyondtrading.mixin;

import com.beyondtrading.entity.AINPCEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Run after vanilla spawn checks, before NBT, passengers and spawn processors are applied. */
@Mixin(EntityType.class)
abstract class VillagerFactoryMixin {
    @Inject(method = "create(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/EntitySpawnRequest;)Lnet/minecraft/world/entity/Entity;",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/EntityType$EntityFactory;create(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/entity/Entity;"),
        cancellable = true)
    private void beyondtrading$createAgent(Level level, EntitySpawnRequest request,
                                           CallbackInfoReturnable<Entity> callback) {
        if (level instanceof ServerLevel && (Object) this == EntityTypes.VILLAGER) {
            callback.setReturnValue(new AINPCEntity(EntityTypes.VILLAGER, level));
        }
    }
}
