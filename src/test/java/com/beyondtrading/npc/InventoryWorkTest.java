package com.beyondtrading.npc;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.goal.GoalType;
import com.beyondtrading.npc.goal.WorkGoal;
import com.beyondtrading.npc.schedule.InventoryPlan;
import com.beyondtrading.npc.schedule.VillageCoordinator;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InventoryWorkTest extends InventoryFixture {
    private ServerLevel level;
    private AINPCEntity npc;
    private ServerPlayer player;
    private SimpleContainer stock;
    private Inventory pack;

    @BeforeEach
    void setUp() {
        level = mock(ServerLevel.class);
        npc = mock(AINPCEntity.class);
        player = mock(ServerPlayer.class);
        stock = new SimpleContainer(8);
        pack = new Inventory(player, new EntityEquipment());
        when(npc.isAlive()).thenReturn(true);
        when(npc.level()).thenReturn(level);
        when(npc.getBoundingBox()).thenReturn(new AABB(0, 64, 0, 1, 66, 1));
        when(npc.getInventory()).thenReturn(stock);
        when(npc.getNeeds()).thenReturn(new NPCNeeds());
        when(npc.getUUID()).thenReturn(UUID.randomUUID());
        when(npc.getNpcName()).thenReturn("Alex");
        when(player.isAlive()).thenReturn(true);
        when(player.level()).thenReturn(level);
        when(player.getInventory()).thenReturn(pack);
        when(player.getUUID()).thenReturn(UUID.randomUUID());
        when(player.getScoreboardName()).thenReturn("Customer");
    }

    private void work(Profession profession) {
        when(npc.getProfession()).thenReturn(profession);
        WorkGoal goal = new WorkGoal(profession == Profession.MERCHANT ? GoalType.TRADE : GoalType.WORK, 42);
        goal.start(npc);
        for (int i = 0; i < 42; i++) goal.tick(npc);
    }

    @Test
    void conversationAndRepeatedWorkNeverAuthorizePlayerTransactions() {
        when(npc.getLastPlayerInteracted()).thenReturn(player);
        when(npc.hasRecentPlayerInteraction()).thenReturn(true);
        ItemStack pick = new ItemStack(Items.IRON_PICKAXE);
        pick.setDamageValue(180);
        pack.setItem(0, pick);
        pack.setItem(1, new ItemStack(Items.EMERALD, 2));
        pack.setItem(2, new ItemStack(Items.IRON_INGOT, 2));
        pack.setItem(3, new ItemStack(Items.PAPER, 6));
        pack.setItem(4, new ItemStack(Items.LEATHER, 2));
        stock.setItem(0, new ItemStack(Items.WHEAT, 6));
        stock.setItem(1, new ItemStack(Items.PAPER, 3));
        stock.setItem(2, new ItemStack(Items.LEATHER));
        ItemStack ownTool = pick.copy();
        stock.setItem(3, ownTool);
        stock.setItem(4, new ItemStack(Items.IRON_INGOT));
        work(Profession.MERCHANT);
        work(Profession.BLACKSMITH);
        work(Profession.LIBRARIAN);
        assertEquals(2, stock.countItem(Items.BREAD));
        assertEquals(1, stock.countItem(Items.BOOK));
        assertEquals(80, stock.getItem(3).getDamageValue());
        assertEquals(180, pack.getItem(0).getDamageValue());
        assertEquals(2, pack.countItem(Items.EMERALD));
        assertEquals(2, pack.countItem(Items.IRON_INGOT));
        assertEquals(6, pack.countItem(Items.PAPER));
        assertEquals(2, pack.countItem(Items.LEATHER));
        assertEquals(0, pack.countItem(Items.BREAD));
        assertEquals(0, pack.countItem(Items.BOOK));
    }

    @Test
    void oneExplicitTradeMovesRealComponentVariantsAndCannotRepeatWithoutPayment() {
        when(npc.getProfession()).thenReturn(Profession.MERCHANT);
        pack.setItem(0, named(Items.EMERALD, 1, "Minted"));
        stock.setItem(0, named(Items.BREAD, 1, "Rye"));
        stock.setItem(1, named(Items.BREAD, 3, "Oat"));
        assertTrue(WorkGoal.acceptService(npc, player).success());
        work(Profession.MERCHANT);
        assertFalse(WorkGoal.acceptService(npc, player).success());
        assertEquals(0, pack.countItem(Items.EMERALD));
        assertEquals(1, stock.countItem(Items.EMERALD));
        assertEquals("Minted", stock.getItem(0).getHoverName().getString());
        assertEquals(2, stock.countItem(Items.BREAD));
        assertEquals(2, pack.countItem(Items.BREAD));
        assertEquals("Rye", pack.getItem(0).getHoverName().getString());
        assertEquals("Oat", pack.getItem(1).getHoverName().getString());
        verify(npc, times(1)).addOrUpdateRelationship(any());
    }

    @Test
    void tradeRequiresSpaceOnBothSidesAndCanReuseNewlyFreedSlots() {
        when(npc.getProfession()).thenReturn(Profession.MERCHANT);
        for (int i = 1; i < Inventory.INVENTORY_SIZE; i++) pack.setItem(i, new ItemStack(Items.STONE, 64));
        for (int i = 1; i < stock.getContainerSize(); i++) stock.setItem(i, new ItemStack(Items.STONE, 64));
        pack.setItem(0, new ItemStack(Items.EMERALD, 2));
        stock.setItem(0, new ItemStack(Items.BREAD, 2));
        WorkGoal.acceptService(npc, player);
        assertEquals(2, pack.countItem(Items.EMERALD));
        assertEquals(2, stock.countItem(Items.BREAD));
        assertEquals(0, pack.countItem(Items.BREAD));
        assertEquals(0, stock.countItem(Items.EMERALD));

        pack.setItem(0, new ItemStack(Items.EMERALD));
        stock.setItem(0, new ItemStack(Items.BREAD, 3));
        WorkGoal.acceptService(npc, player);
        assertEquals(1, pack.countItem(Items.EMERALD));
        assertEquals(3, stock.countItem(Items.BREAD));

        stock.setItem(0, new ItemStack(Items.BREAD, 2));
        WorkGoal.acceptService(npc, player);
        assertEquals(2, pack.countItem(Items.BREAD));
        assertEquals(1, stock.countItem(Items.EMERALD));
        assertEquals(0, pack.countItem(Items.EMERALD));
        assertEquals(0, stock.countItem(Items.BREAD));
    }

    @Test
    void bookmakingDebitsSplitStacksOnlyWhenEveryIngredientAndOutputFit() {
        when(npc.getProfession()).thenReturn(Profession.LIBRARIAN);
        pack.setItem(0, new ItemStack(Items.PAPER, 2));
        pack.setItem(1, named(Items.PAPER, 2, "Stationery"));
        WorkGoal.acceptService(npc, player);
        assertEquals(4, pack.countItem(Items.PAPER));
        pack.setItem(2, new ItemStack(Items.LEATHER));
        WorkGoal.acceptService(npc, player);
        WorkGoal.acceptService(npc, player);
        assertEquals(1, pack.countItem(Items.PAPER));
        assertEquals("Stationery", pack.getItem(1).getHoverName().getString());
        assertEquals(0, pack.countItem(Items.LEATHER));
        assertEquals(1, pack.countItem(Items.BOOK));

        for (int i = 2; i < Inventory.INVENTORY_SIZE; i++) pack.setItem(i, new ItemStack(Items.STONE));
        pack.setItem(0, new ItemStack(Items.PAPER, 5));
        pack.setItem(1, new ItemStack(Items.LEATHER, 2));
        WorkGoal.acceptService(npc, player);
        assertEquals(5, pack.countItem(Items.PAPER));
        assertEquals(2, pack.countItem(Items.LEATHER));
        assertEquals(0, pack.countItem(Items.BOOK));
    }

    @Test
    void repairDebitsExactlyOneIngotAndKeepsToolComponents() {
        when(npc.getProfession()).thenReturn(Profession.BLACKSMITH);
        ItemStack pick = named(Items.IRON_PICKAXE, 1, "Miner");
        pick.setDamageValue(180);
        pack.setSelectedSlot(2);
        pack.setItem(2, pick);
        pack.setItem(1, new ItemStack(Items.IRON_INGOT));
        WorkGoal.acceptService(npc, player);
        WorkGoal.acceptService(npc, player);
        assertEquals(0, pack.countItem(Items.IRON_INGOT));
        assertEquals(80, pack.getSelectedItem().getDamageValue());
        assertEquals("Miner", pack.getSelectedItem().getHoverName().getString());
        pack.setItem(1, new ItemStack(Items.IRON_INGOT, 2));
        WorkGoal.acceptService(npc, player);
        WorkGoal.acceptService(npc, player);
        assertEquals(1, pack.countItem(Items.IRON_INGOT));
        assertEquals(0, pack.getSelectedItem().getDamageValue());
    }

    @Test
    void distanceDimensionAvailabilityAndTradingAreCheckedBeforeAccessingMaterials() {
        when(npc.getProfession()).thenReturn(Profession.LIBRARIAN);
        pack.setItem(0, new ItemStack(Items.PAPER, 30));
        pack.setItem(1, new ItemStack(Items.LEATHER, 10));
        when(npc.distanceToSqr(player)).thenReturn(17.0);
        WorkGoal.acceptService(npc, player);
        when(npc.distanceToSqr(player)).thenReturn(16.0);
        ServerLevel away = mock(ServerLevel.class);
        when(player.level()).thenReturn(away);
        WorkGoal.acceptService(npc, player);
        when(player.level()).thenReturn(level);
        when(npc.isTrading()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(npc.isTrading()).thenReturn(false);
        when(npc.isInConversation()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(npc.isInConversation()).thenReturn(false);
        when(npc.isNoAi()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(npc.isNoAi()).thenReturn(false);
        when(npc.isPassenger()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(npc.isPassenger()).thenReturn(false);
        when(player.isSpectator()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(player.isSpectator()).thenReturn(false);
        when(player.hasDisconnected()).thenReturn(true);
        WorkGoal.acceptService(npc, player);
        when(player.hasDisconnected()).thenReturn(false);
        when(npc.isAlive()).thenReturn(false);
        WorkGoal.acceptService(npc, player);
        verify(player, never()).getInventory();
        assertEquals(30, pack.countItem(Items.PAPER));
        assertEquals(10, pack.countItem(Items.LEATHER));
        assertEquals(0, pack.countItem(Items.BOOK));
    }

    @Test
    void fullInventoryCannotConsumeIngredientsWithoutRoomForCraftedItems() {
        stock.setItem(0, new ItemStack(Items.WHEAT, 7));
        stock.setItem(1, new ItemStack(Items.PAPER, 4));
        stock.setItem(2, new ItemStack(Items.LEATHER, 2));
        for (int i = 3; i < stock.getContainerSize(); i++) stock.setItem(i, new ItemStack(Items.STONE));
        work(Profession.MERCHANT);
        work(Profession.LIBRARIAN);
        assertEquals(7, stock.countItem(Items.WHEAT));
        assertEquals(4, stock.countItem(Items.PAPER));
        assertEquals(2, stock.countItem(Items.LEATHER));
        assertEquals(0, stock.countItem(Items.BREAD));
        assertEquals(0, stock.countItem(Items.BOOK));
    }

    @Test
    void staleAndClampedWritesLeaveBothInventoriesIntact() {
        stock.setItem(0, new ItemStack(Items.BREAD, 5));
        InventoryPlan stale = new InventoryPlan(stock);
        stale.take(Items.BREAD, 2);
        stock.getItem(0).shrink(1);
        assertFalse(InventoryPlan.commit(stale));
        assertEquals(4, stock.countItem(Items.BREAD));

        SimpleContainer clamping = new SimpleContainer(1) {
            @Override public void setItem(int slot, ItemStack stack) {
                stack.limitSize(1);
                super.setItem(slot, stack);
            }
        };
        assertTrue(InventoryPlan.move(stock, 0, clamping, 4).isEmpty());
        assertEquals(4, stock.countItem(Items.BREAD));
        assertTrue(clamping.isEmpty());
    }

    @Test
    void coordinationMovesTheMatchingVariantOnlyAndPriorityNeverScansTheWorld() {
        AINPCEntity target = mock(AINPCEntity.class);
        SimpleContainer recipient = new SimpleContainer(1);
        when(target.isAlive()).thenReturn(true);
        when(target.getInventory()).thenReturn(recipient);
        when(target.getNeeds()).thenReturn(new NPCNeeds());
        when(target.getProfession()).thenReturn(Profession.BLACKSMITH);
        when(target.getUUID()).thenReturn(UUID.randomUUID());
        when(target.getNpcName()).thenReturn("Sam");
        assertEquals(1, VillageCoordinator.supportPriority(target));
        verify(target, never()).level();
        when(target.level()).thenReturn(level);
        stock.setItem(0, named(Items.IRON_INGOT, 2, "A"));
        stock.setItem(1, named(Items.IRON_INGOT, 2, "B"));
        recipient.setItem(0, named(Items.IRON_INGOT, 63, "B"));
        VillageCoordinator.coordinate(npc, target);
        VillageCoordinator.coordinate(npc, target);
        assertEquals(2, stock.getItem(0).getCount());
        assertEquals(1, stock.getItem(1).getCount());
        assertEquals("B", recipient.getItem(0).getHoverName().getString());
        assertEquals(64, recipient.countItem(Items.IRON_INGOT));
    }
}
