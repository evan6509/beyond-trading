package com.beyondtrading;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.entity.ModEntities;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class MixinSmokeTest {
    @Test
    void loaderTransformsBothCreationPathsAndKeepsVanillaTrading() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        assertSame(EntityTypes.VILLAGER, ModEntities.AI_NPC);
        assertTrue(Arrays.stream(EntityType.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().contains("beyondtrading$createAgent")));
        assertTrue(Arrays.stream(Villager.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().contains("beyondtrading$createBaby")));
        assertTrue(Arrays.stream(net.minecraft.server.network.ServerGamePacketListenerImpl.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().contains("beyondtrading$captureChatRoute")));
        assertTrue(Arrays.stream(net.minecraft.server.level.ServerPlayer.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().contains("beyondtrading$protectPlayerDrop")));
        assertTrue(Arrays.stream(net.minecraft.world.entity.item.ItemEntity.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().contains("beyondtrading$protectMergedDrop")));
        assertFalse(Arrays.stream(AINPCEntity.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().equals("customServerAiStep")));
        var metadata = net.fabricmc.loader.api.FabricLoader.getInstance()
            .getModContainer("beyondtrading").orElseThrow().findPath("fabric.mod.json").orElseThrow();
        try (var stream = java.nio.file.Files.newInputStream(metadata)) {
            var json = com.google.gson.JsonParser.parseString(new String(stream.readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8));
            assertEquals("26.2", json.getAsJsonObject().getAsJsonObject("depends").get("minecraft").getAsString());
        }
    }
}
