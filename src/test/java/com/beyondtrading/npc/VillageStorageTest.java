package com.beyondtrading.npc;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.goal.RestockGoal;
import com.beyondtrading.npc.goal.WorkGoal;
import com.beyondtrading.npc.schedule.VillageCoordinator;
import com.beyondtrading.npc.schedule.VillageStorage;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.LockCode;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VillageStorageTest extends InventoryFixture {
    private static final BlockPos HERE = new BlockPos(14, 64, 8);
    private final Map<BlockPos, BlockEntity> blocks = new HashMap<>();
    private AINPCEntity npc;
    private SimpleContainer stock;
    private ServerLevel level;
    private ServerChunkCache chunks;

    @BeforeEach
    void setUp() {
        npc = mock(AINPCEntity.class);
        level = mock(ServerLevel.class);
        chunks = mock(ServerChunkCache.class);
        LevelChunk chunk = mock(LevelChunk.class);
        var rules = mock(GameRules.class);
        when(level.getGameRules()).thenReturn(rules);
        when(rules.get(GameRules.MOB_GRIEFING)).thenReturn(true);
        when(level.getChunkSource()).thenReturn(chunks);
        when(chunks.getChunkNow(0, 0)).thenReturn(chunk);
        when(chunk.getBlockEntities()).thenReturn(blocks);
        when(level.registryAccess()).thenReturn(RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        when(npc.level()).thenReturn(level);
        when(npc.blockPosition()).thenReturn(HERE);
        when(npc.position()).thenReturn(Vec3.atCenterOf(HERE));
        when(npc.getBoundingBox()).thenReturn(new AABB(14, 64, 8, 15, 66, 9));
        when(npc.getNeeds()).thenReturn(new NPCNeeds());
        when(npc.getProfession()).thenReturn(Profession.MERCHANT);
        stock = new SimpleContainer(8);
        when(npc.getInventory()).thenReturn(stock);
    }

    private BarrelBlockEntity barrel(BlockPos pos, String name) {
        BarrelBlockEntity barrel = new BarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.applyComponentsFromItemStack(named(Items.BARREL, 1, name));
        blocks.put(pos, barrel);
        return barrel;
    }

    @Test
    void privateLockedLootAndDistantContainersAreNeverReadEvenForSnapshots() {
        BarrelBlockEntity privateBarrel = spy(barrel(HERE.west(), "Village Pantry "));
        BarrelBlockEntity distant = spy(barrel(HERE.offset(-4, 0, 4), "Village Pantry"));
        BarrelBlockEntity locked = spy(barrel(HERE.north(), "Village Pantry"));
        ItemStack lockedItem = named(Items.BARREL, 1, "Village Pantry");
        lockedItem.set(DataComponents.LOCK, new LockCode(ItemPredicate.Builder.item()
            .withCount(MinMaxBounds.Ints.exactly(1)).build()));
        locked.applyComponentsFromItemStack(lockedItem);
        assertTrue(locked.isLocked());
        BarrelBlockEntity loot = spy(barrel(HERE.east(), "Village Pantry"));
        loot.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
        ChestBlockEntity chest = spy(new ChestBlockEntity(HERE.above(), Blocks.CHEST.defaultBlockState()));
        chest.applyComponentsFromItemStack(named(Items.CHEST, 1, "Village Pantry"));
        for (BlockEntity entity : List.of(privateBarrel, distant, locked, loot, chest)) {
            blocks.put(entity.getBlockPos(), entity);
            clearInvocations(entity);
        }
        when(npc.getWorkplacePos()).thenReturn(HERE.offset(-4, 0, 4));
        BarrelBlockEntity pantry = barrel(HERE.south(), "Village Pantry");
        pantry.setItem(0, named(Items.BREAD, 3, "Rye"));
        pantry.setItem(1, new ItemStack(Items.DIAMOND, 20));
        assertEquals(3, VillageCoordinator.snapshot(npc).foodItems());
        ItemStack eaten = VillageStorage.takeFood(npc);
        assertEquals(1, eaten.getCount());
        assertEquals("Rye", eaten.getHoverName().getString());
        assertEquals(2, VillageStorage.restock(npc).getCount());
        assertTrue(VillageStorage.restock(npc).isEmpty());
        assertEquals(20, pantry.countItem(Items.DIAMOND));
        stock.setItem(1, new ItemStack(Items.WHEAT, 10));
        assertEquals(10, VillageStorage.depositFarmGoods(npc));
        assertEquals(10, pantry.countItem(Items.WHEAT));
        assertSame(BuiltInLootTables.SIMPLE_DUNGEON, loot.getLootTable());
        for (var excluded : List.of(privateBarrel, distant, locked, loot)) {
            verify(excluded, never()).getItem(anyInt());
            verify(excluded, never()).setItem(anyInt(), any());
        }
        verify(chest, never()).getItem(anyInt());
        verify(chest, never()).setItem(anyInt(), any());
        verify(level, never()).getBlockEntity(any());
    }

    @Test
    void unloadingOrRenamingAPantryRevokesAccessWithoutLoadingChunks() {
        BarrelBlockEntity pantry = barrel(HERE.west(), "Village Pantry");
        pantry.setItem(0, new ItemStack(Items.BREAD, 4));
        assertEquals(4, VillageCoordinator.snapshot(npc).foodItems());
        verify(chunks, times(2)).getChunkNow(anyInt(), anyInt());
        when(chunks.getChunkNow(0, 0)).thenReturn(null);
        assertTrue(VillageStorage.takeFood(npc).isEmpty());
        assertEquals(0, VillageCoordinator.snapshot(npc).foodItems());
        assertEquals(4, pantry.countItem(Items.BREAD));
        verify(level, never()).getChunk(anyInt(), anyInt());
        LevelChunk reloaded = mock(LevelChunk.class);
        when(reloaded.getBlockEntities()).thenReturn(blocks);
        when(chunks.getChunkNow(0, 0)).thenReturn(reloaded);
        pantry.applyComponentsFromItemStack(named(Items.BARREL, 1, "Private"));
        pantry.setItem(0, new ItemStack(Items.BREAD, 4));
        assertTrue(VillageStorage.takeFood(npc).isEmpty());
        assertEquals(4, pantry.countItem(Items.BREAD));
    }

    @Test
    void restockMovesOneOfSixteenAndNeverFallsBackToArbitrarySupplies() {
        BarrelBlockEntity pantry = barrel(HERE.south(), "Village Pantry");
        pantry.setItem(0, new ItemStack(Items.DIAMOND));
        pantry.setItem(1, new ItemStack(Items.IRON_INGOT));
        pantry.setItem(2, named(Items.BREAD, 16, "Rye"));
        stock.setItem(0, named(Items.BREAD, 63, "Rye"));
        for (int i = 1; i < stock.getContainerSize(); i++) stock.setItem(i, new ItemStack(Items.STONE, 64));
        RestockGoal goal = new RestockGoal();
        goal.start(npc);
        goal.tick(npc);
        assertEquals(64, stock.countItem(Items.BREAD));
        assertEquals(15, pantry.countItem(Items.BREAD));
        assertEquals("Rye", pantry.getItem(2).getHoverName().getString());
        stock.clearContent();
        when(npc.getProfession()).thenReturn(Profession.NONE);
        assertTrue(VillageStorage.restock(npc).isEmpty());
        assertEquals(1, pantry.countItem(Items.DIAMOND));
        assertEquals(1, pantry.countItem(Items.IRON_INGOT));
        assertEquals(15, pantry.countItem(Items.BREAD));
    }

    @Test
    void farmDepositsRespectStackLimitsComponentIdentityAndOverflow() {
        BarrelBlockEntity pantry = barrel(HERE.south(), "Village Pantry");
        pantry.setItem(0, named(Items.WHEAT, 63, "A"));
        for (int i = 2; i < pantry.getContainerSize(); i++) pantry.setItem(i, new ItemStack(Items.STONE, 64));
        stock.setItem(0, named(Items.WHEAT, 64, "A"));
        stock.setItem(1, named(Items.WHEAT, 64, "A"));
        stock.setItem(2, named(Items.WHEAT, 12, "B"));
        stock.setItem(3, new ItemStack(Items.EMERALD));
        assertEquals(65, VillageStorage.depositFarmGoods(npc));
        assertEquals(0, VillageStorage.depositFarmGoods(npc));
        assertEquals(128, pantry.countItem(Items.WHEAT));
        assertEquals(64, pantry.getItem(0).getCount());
        assertEquals(64, pantry.getItem(1).getCount());
        assertEquals("A", pantry.getItem(1).getHoverName().getString());
        assertEquals(63, stock.getItem(1).getCount());
        assertEquals(12, stock.getItem(2).getCount());
        assertEquals("B", stock.getItem(2).getHoverName().getString());
        assertEquals(1, stock.countItem(Items.EMERALD));
    }

    private void nearby(ItemEntity... items) {
        doAnswer(invocation -> {
            Predicate<ItemEntity> eligible = invocation.getArgument(2);
            List<ItemEntity> found = invocation.getArgument(3);
            int limit = invocation.getArgument(4);
            for (ItemEntity item : items) {
                if (found.size() < limit && eligible.test(item)) found.add(item);
            }
            return null;
        }).when(level).<ItemEntity>getEntities(any(), any(AABB.class), any(), anyList(), anyInt());
    }

    @Test
    void explorerAndRestockerLeaveReservedDelayedAndThrownDropsAndPreservePartialStacks() {
        ItemEntity reserved = new ItemEntity(level, 14, 64, 8, named(Items.BREAD, 16, "Rye"));
        reserved.setTarget(UUID.randomUUID());
        ItemEntity delayed = new ItemEntity(level, 14, 64, 8, named(Items.BREAD, 16, "Rye"));
        delayed.setNeverPickUp();
        ItemEntity thrown = new ItemEntity(level, 14, 64, 8, named(Items.BREAD, 16, "Rye"));
        thrown.setThrower(reserved);
        ItemEntity free = new ItemEntity(level, 14, 64, 8, named(Items.BREAD, 16, "Rye"));
        nearby(reserved, delayed, thrown, free);
        stock.setItem(0, named(Items.BREAD, 63, "Rye"));
        for (int i = 1; i < stock.getContainerSize(); i++) stock.setItem(i, new ItemStack(Items.STONE));
        when(npc.getProfession()).thenReturn(Profession.EXPLORER);
        WorkGoal goal = new WorkGoal(1);
        goal.start(npc);
        goal.tick(npc);
        assertEquals(64, stock.countItem(Items.BREAD));
        assertEquals(15, free.getItem().getCount());
        assertEquals("Rye", free.getItem().getHoverName().getString());
        assertTrue(free.isAlive());

        stock.getItem(0).shrink(1);
        RestockGoal restock = new RestockGoal();
        restock.start(npc);
        restock.tick(npc);
        assertEquals(64, stock.countItem(Items.BREAD));
        assertEquals(14, free.getItem().getCount());
        stock.clearContent();
        assertEquals(14, VillageStorage.gather(npc).getCount());
        assertFalse(free.isAlive());
        for (ItemEntity item : List.of(reserved, delayed, thrown)) {
            assertTrue(item.isAlive());
            assertEquals(16, item.getItem().getCount());
        }
    }

    @Test
    void deathDropsUnrelatedEquipmentAndDisabledMobGriefingPreventGathering() {
        var droppedBread = new ItemEntity(level, 14, 64, 8, new ItemStack(Items.BREAD));
        droppedBread.addTag(VillageStorage.PLAYER_DROP);
        var tool = new ItemEntity(level, 14, 64, 8, new ItemStack(Items.IRON_PICKAXE));
        nearby(droppedBread, tool);
        when(npc.getProfession()).thenReturn(Profession.EXPLORER);
        assertTrue(VillageStorage.gather(npc).isEmpty());
        assertTrue(droppedBread.isAlive());
        assertTrue(tool.isAlive());
        var loose = new ItemEntity(level, 14, 64, 8, new ItemStack(Items.BREAD));
        nearby(loose);
        when(level.getGameRules().get(GameRules.MOB_GRIEFING)).thenReturn(false);
        var work = new WorkGoal(1);
        work.start(npc);
        work.tick(npc);
        var restock = new RestockGoal();
        restock.start(npc);
        restock.tick(npc);
        assertTrue(loose.isAlive());
        assertTrue(stock.isEmpty());
    }

    private void farm() {
        when(npc.getProfession()).thenReturn(Profession.FARMER);
        GameRules rules = mock(GameRules.class);
        when(level.getGameRules()).thenReturn(rules);
        when(rules.get(GameRules.MOB_GRIEFING)).thenReturn(true);
        WorkGoal goal = new WorkGoal(1);
        goal.start(npc);
        goal.tick(npc);
    }

    @Test
    void harvestRequiresRoomForBothProductsAndOnlyUsesLoadedPlots() {
        CropBlock wheat = (CropBlock) Blocks.WHEAT;
        when(level.hasChunkAt(HERE)).thenReturn(true);
        when(level.getBlockState(HERE)).thenReturn(wheat.getStateForAge(wheat.getMaxAge()));
        for (int i = 1; i < stock.getContainerSize(); i++) stock.setItem(i, new ItemStack(Items.STONE));
        farm();
        verify(level, never()).setBlock(any(), any(), anyInt());
        assertEquals(0, stock.countItem(Items.WHEAT));
        assertEquals(0, stock.countItem(Items.WHEAT_SEEDS));
        stock.setItem(1, ItemStack.EMPTY);
        when(level.setBlock(HERE, wheat.getStateForAge(0), Block.UPDATE_ALL)).thenReturn(true);
        farm();
        assertEquals(1, stock.countItem(Items.WHEAT));
        assertEquals(1, stock.countItem(Items.WHEAT_SEEDS));
    }

    @Test
    void failedPlantingRetainsTheOriginalSeedStack() {
        when(level.hasChunkAt(HERE)).thenReturn(true);
        when(level.getBlockState(HERE)).thenReturn(Blocks.FARMLAND.defaultBlockState());
        when(level.getBlockState(HERE.above())).thenReturn(Blocks.AIR.defaultBlockState());
        stock.setItem(0, named(Items.WHEAT_SEEDS, 3, "Winter"));
        farm();
        verify(level).setBlock(HERE.above(), Blocks.WHEAT.defaultBlockState(), Block.UPDATE_ALL);
        assertEquals(3, stock.countItem(Items.WHEAT_SEEDS));
        assertEquals("Winter", stock.getItem(0).getHoverName().getString());
    }
}
