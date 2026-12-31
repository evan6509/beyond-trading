package com.beyondtrading.npc.schedule;

import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

/**
 * A short-lived, server-thread edit of vanilla inventory slots. Stage all costs and
 * outputs before committing. In particular a cost can free a slot for an output.
 * Equipment and offhand slots are never used as player storage.
 */
public final class InventoryPlan {
    private final Container container;
    private final ItemStack[] before;
    private final ItemStack[] after;

    public InventoryPlan(Container container) {
        this.container = container;
        int size = container instanceof Inventory ? Inventory.INVENTORY_SIZE : container.getContainerSize();
        before = new ItemStack[size];
        for (int slot = 0; slot < size; slot++) before[slot] = container.getItem(slot).copy();
        // All edits below replace stacks. Never mutate the snapshots in place.
        after = before.clone();
    }

    /** Keep separate component variants separate, including when paying across slots. */
    public List<ItemStack> take(Item item, int count) {
        if (count <= 0) return List.of();
        int available = 0;
        for (ItemStack stack : after) {
            if (stack.is(item)) available += stack.getCount();
        }
        if (available < count) return List.of();

        List<ItemStack> taken = new ArrayList<>();
        for (int slot = 0; slot < after.length && count > 0; slot++) {
            if (!after[slot].is(item)) continue;
            ItemStack part = takeSlot(slot, count);
            taken.add(part);
            count -= part.getCount();
        }
        return taken;
    }

    ItemStack takeSlot(int slot, int limit) {
        ItemStack stack = after[slot];
        int count = Math.min(stack.getCount(), limit);
        if (count <= 0) return ItemStack.EMPTY;
        after[slot] = stack.copyWithCount(stack.getCount() - count);
        return stack.copyWithCount(count);
    }

    /** Stage a repair and its cost together, leaving the actual held stack untouched on failure. */
    public boolean repair(int slot) {
        ItemStack tool = after[slot];
        if (!tool.isDamageableItem() || tool.getDamageValue() <= 0
            || tool.is(Items.IRON_INGOT)
            || take(Items.IRON_INGOT, 1).isEmpty()) return false;
        ItemStack repaired = tool.copy();
        repaired.setDamageValue(Math.max(0, tool.getDamageValue() - 100));
        after[slot] = repaired;
        return true;
    }

    /** Return the exact number staged, without changing the supplied stack. */
    public int insert(ItemStack stack) {
        int left = stack.getCount();
        // Merge matching stacks first, then distribute the remainder over empty slots.
        for (boolean empty : new boolean[] {false, true}) {
            for (int slot = 0; slot < after.length && left > 0; slot++) {
                ItemStack current = after[slot];
                if (current.isEmpty() != empty || !container.canPlaceItem(slot, stack)) continue;
                if (!empty && !ItemStack.isSameItemSameComponents(current, stack)) continue;
                int room = container.getMaxStackSize(stack) - current.getCount();
                if (room <= 0) continue;
                int count = Math.min(left, room);
                after[slot] = stack.copyWithCount(current.getCount() + count);
                left -= count;
            }
        }
        return stack.getCount() - left;
    }

    public boolean insertAll(List<ItemStack> stacks) {
        for (ItemStack stack : stacks) {
            if (insert(stack) != stack.getCount()) return false;
        }
        return true;
    }

    /** Move only what fits. Anything else remains in its original slot. */
    public static ItemStack move(Container from, int slot, Container to, int limit) {
        if (from == to || limit <= 0) return ItemStack.EMPTY;
        InventoryPlan source = new InventoryPlan(from);
        if (slot < 0 || slot >= source.after.length) return ItemStack.EMPTY;
        ItemStack stack = source.after[slot];
        if (stack.isEmpty() || !from.canTakeItem(to, slot, stack)) return ItemStack.EMPTY;
        InventoryPlan destination = new InventoryPlan(to);
        int count = destination.insert(stack.copyWithCount(Math.min(limit, stack.getCount())));
        if (count == 0) return ItemStack.EMPTY;
        ItemStack moved = source.takeSlot(slot, count);
        return commit(source, destination) ? moved : ItemStack.EMPTY;
    }

    private boolean matches(ItemStack[] slots) {
        for (int slot = 0; slot < slots.length; slot++) {
            if (!ItemStack.matches(slots[slot], container.getItem(slot))) return false;
        }
        return true;
    }

    private void write(ItemStack[] slots) {
        for (int slot = 0; slot < slots.length; slot++) {
            if (!ItemStack.matches(before[slot], after[slot])) {
                // Vanilla setItem can clamp its argument in place. Keep the plan independent.
                container.setItem(slot, slots[slot].copy());
            }
        }
        container.setChanged();
    }

    /** Reject stale plans and roll both sides back if a container rejects or clamps a write. */
    public static boolean commit(InventoryPlan... plans) {
        for (InventoryPlan plan : plans) {
            if (!plan.matches(plan.before)) return false;
        }
        boolean success = false;
        try {
            for (InventoryPlan plan : plans) plan.write(plan.after);
            for (InventoryPlan plan : plans) {
                if (!plan.matches(plan.after)) return false;
            }
            success = true;
            return true;
        } finally {
            if (!success) {
                for (InventoryPlan plan : plans) plan.write(plan.before);
            }
        }
    }
}
