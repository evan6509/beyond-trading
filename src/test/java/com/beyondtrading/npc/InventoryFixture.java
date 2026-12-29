package com.beyondtrading.npc;

import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;

import java.util.List;

/** In-memory item defaults for tests without a server or a data pack reload. */
abstract class InventoryFixture {
    @BeforeAll
    static void bootstrapInventoryItems() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (Item item : List.of(Items.AIR, Items.BARREL, Items.CHEST, Items.BOOK, Items.BREAD,
            Items.DIAMOND, Items.EMERALD, Items.IRON_INGOT, Items.IRON_PICKAXE, Items.LEATHER,
            Items.PAPER, Items.STONE, Items.WHEAT, Items.WHEAT_SEEDS)) {
            var holder = item.builtInRegistryHolder();
            if (holder.areComponentsBound()) continue;
            var components = DataComponentMap.builder()
                .addAll(DataComponents.COMMON_ITEM_COMPONENTS)
                .set(DataComponents.ITEM_NAME, Component.translatable(item.getDescriptionId()))
                .set(DataComponents.MAX_STACK_SIZE, item == Items.IRON_PICKAXE ? 1 : 64);
            if (item == Items.IRON_PICKAXE) {
                components.set(DataComponents.MAX_DAMAGE, 250).set(DataComponents.DAMAGE, 0);
            }
            holder.bindComponents(components.build());
        }
    }

    static ItemStack named(Item item, int count, String name) {
        ItemStack stack = new ItemStack(item, count);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }
}
