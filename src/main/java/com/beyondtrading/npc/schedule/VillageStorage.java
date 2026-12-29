package com.beyondtrading.npc.schedule;

import com.beyondtrading.entity.AINPCEntity;
import net.minecraft.advancements.predicates.NbtPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.entity.EntityTypeTest;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Shared access rules for village stock, including read-only observations. */
public final class VillageStorage {
    public static final String PLAYER_DROP = "beyondtrading_player_drop";
    private static final int REACH = 4;
    private static final int BATCH = 16;

    private VillageStorage() {}

    private static boolean isPantry(BlockEntity entity) {
        if (!(entity instanceof BarrelBlockEntity barrel)
            || barrel.getClass() != BarrelBlockEntity.class || barrel.isRemoved()
            || barrel.getType() != BlockEntityTypes.BARREL || !barrel.getBlockState().is(Blocks.BARREL)
            || barrel.isLocked() || barrel.getLootTable() != null) return false;
        var name = barrel.getCustomName();
        return name != null && "Village Pantry".equals(name.getString());
    }

    /** Look up at most four already-loaded chunks. Never create a block entity or unpack loot. */
    static List<BarrelBlockEntity> pantries(AINPCEntity npc) {
        if (!(npc.level() instanceof ServerLevel level)) return List.of();
        BlockPos center = npc.blockPosition();
        int minX = center.getX() - REACH, maxX = center.getX() + REACH;
        int minZ = center.getZ() - REACH, maxZ = center.getZ() + REACH;
        List<BarrelBlockEntity> pantries = new ArrayList<>();
        for (int x = minX >> 4; x <= maxX >> 4; x++) {
            for (int z = minZ >> 4; z <= maxZ >> 4; z++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                var entities = chunk.getBlockEntities();
                if (entities.isEmpty()) continue;
                // Probe a bounded box even in chunks containing thousands of block entities.
                for (BlockPos pos : BlockPos.betweenClosed(
                    Math.max(minX, x << 4), center.getY() - REACH, Math.max(minZ, z << 4),
                    Math.min(maxX, (x << 4) + 15), center.getY() + REACH, Math.min(maxZ, (z << 4) + 15))) {
                    BlockEntity entity = entities.get(pos);
                    if (entity == null || pos.distToCenterSqr(npc.position()) > REACH * REACH) continue;
                    if (isPantry(entity)) pantries.add((BarrelBlockEntity) entity);
                }
            }
        }
        return pantries;
    }

    public static boolean isFood(ItemStack stack) {
        return stack.is(Items.BREAD) || stack.is(Items.CARROT) || stack.is(Items.POTATO)
            || stack.is(Items.BEETROOT) || stack.is(Items.WHEAT);
    }

    private static boolean isSeed(ItemStack stack) {
        return stack.is(Items.WHEAT_SEEDS) || stack.is(Items.BEETROOT_SEEDS)
            || stack.is(Items.CARROT) || stack.is(Items.POTATO);
    }

    static boolean isUseful(AINPCEntity npc, ItemStack stack) {
        if (npc.getNeeds().hunger() < 35 && isFood(stack)) return true;
        if (npc.getNeeds().hungerIsCritical()) return false;
        return switch (npc.getProfession()) {
            case FARMER -> isSeed(stack);
            case BLACKSMITH -> stack.is(Items.IRON_INGOT) || stack.is(Items.COAL);
            case LIBRARIAN -> stack.is(Items.PAPER) || stack.is(Items.LEATHER) || stack.is(Items.BOOK);
            case MERCHANT -> stack.is(Items.BREAD) || stack.is(Items.WHEAT) || stack.is(Items.EMERALD);
            case EXPLORER -> stack.is(Items.COMPASS) || stack.is(Items.MAP) || stack.is(Items.BREAD);
            case NONE -> false;
        };
    }

    public static ItemStack takeFood(AINPCEntity npc) {
        for (BarrelBlockEntity pantry : pantries(npc)) {
            for (int slot = 0; slot < pantry.getContainerSize(); slot++) {
                if (!isFood(pantry.getItem(slot))) continue;
                InventoryPlan plan = new InventoryPlan(pantry);
                ItemStack food = plan.takeSlot(slot, 1);
                if (InventoryPlan.commit(plan)) return food;
            }
        }
        return ItemStack.EMPTY;
    }

    public static ItemStack restock(AINPCEntity npc) {
        for (BarrelBlockEntity pantry : pantries(npc)) {
            for (int slot = 0; slot < pantry.getContainerSize(); slot++) {
                ItemStack stack = pantry.getItem(slot);
                if (stack.isEmpty() || !isUseful(npc, stack) || !npc.getInventory().canAddItem(stack)) continue;
                ItemStack moved = InventoryPlan.move(pantry, slot, npc.getInventory(), BATCH);
                if (!moved.isEmpty()) return moved;
            }
        }
        return ItemStack.EMPTY;
    }

    public static int depositFarmGoods(AINPCEntity npc) {
        int total = 0;
        var inventory = npc.getInventory();
        for (BarrelBlockEntity pantry : pantries(npc)) {
            InventoryPlan from = new InventoryPlan(inventory);
            InventoryPlan to = new InventoryPlan(pantry);
            int moved = 0;
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                ItemStack stack = inventory.getItem(slot);
                if (!isSeed(stack) && !stack.is(Items.WHEAT) && !stack.is(Items.BEETROOT)) continue;
                int count = to.insert(stack);
                from.takeSlot(slot, count);
                moved += count;
            }
            if (moved > 0 && InventoryPlan.commit(from, to)) total += moved;
        }
        return total;
    }

    public static ItemStack gather(AINPCEntity npc) {
        if (!(npc.level() instanceof ServerLevel level)) return ItemStack.EMPTY;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) return ItemStack.EMPTY;
        List<ItemEntity> drops = new ArrayList<>();
        Predicate<ItemEntity> eligible = drop -> drop.isAlive() && !drop.hasPickUpDelay()
            && npc.distanceToSqr(drop) <= REACH * REACH && drop.getOwner() == null
            && !drop.entityTags().contains(PLAYER_DROP) && isUseful(npc, drop.getItem());
        level.getEntities(EntityTypeTest.forClass(ItemEntity.class), npc.getBoundingBox().inflate(REACH),
            eligible, drops, BATCH);
        for (ItemEntity drop : drops) {
            ItemStack stack = drop.getItem();
            if (stack.isEmpty() || !npc.getInventory().canAddItem(stack)) continue;
            // In 26.2 getOwner() resolves the thrower only. The separate pickup
            // reservation and unloaded throwers are visible in vanilla's entity tag.
            var tag = NbtPredicate.getEntityTagToCompare(drop);
            if (tag.contains("Owner") || tag.contains("Thrower")) continue;
            InventoryPlan plan = new InventoryPlan(npc.getInventory());
            int moved = plan.insert(stack.copyWithCount(Math.min(BATCH, stack.getCount())));
            if (moved == 0 || !InventoryPlan.commit(plan)) continue;
            if (moved == stack.getCount()) drop.discard();
            else drop.setItem(stack.copyWithCount(stack.getCount() - moved));
            return stack.copyWithCount(moved);
        }
        return ItemStack.EMPTY;
    }
}
