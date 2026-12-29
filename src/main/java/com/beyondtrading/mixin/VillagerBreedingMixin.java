package com.beyondtrading.mixin;

import com.beyondtrading.entity.AINPCEntity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** 26.2 breeding constructs a baby directly, bypassing EntityType.create. */
@Mixin(Villager.class)
abstract class VillagerBreedingMixin {
    @Redirect(method = "getBreedOffspring(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/AgeableMob;)Lnet/minecraft/world/entity/npc/villager/Villager;",
        at = @At(value = "NEW", target = "net/minecraft/world/entity/npc/villager/Villager"))
    private Villager beyondtrading$createBaby(EntityType<? extends Villager> type, Level level) {
        return new AINPCEntity(type, level);
    }
}
