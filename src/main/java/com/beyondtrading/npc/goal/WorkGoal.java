package com.beyondtrading.npc.goal;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.npc.data.Relationship;
import com.beyondtrading.npc.schedule.InventoryPlan;
import com.beyondtrading.npc.schedule.NPCScheduler;
import com.beyondtrading.npc.schedule.VillageStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.List;

public class WorkGoal extends NPCGoal {
    private boolean arrived;
    private int actionCooldown;
    private int approachTicks;
    private BlockPos workplace;

    public WorkGoal(int durationTicks) {
        this(GoalType.WORK, durationTicks);
    }

    public WorkGoal(GoalType type, int durationTicks) {
        super(type, durationTicks);
    }

    @Override
    public void start(AINPCEntity npc) {
        npc.clearFollowTarget();
        workplace = npc.getWorkplacePos();
        if (workplace != null) {
            npc.getNavigation().moveTo(workplace.getX(), workplace.getY(), workplace.getZ(), 0.6);
            arrived = false;
        } else {
            arrived = true;
        }
        approachTicks = 0;
        actionCooldown = 0;
    }

    @Override
    public void tick(AINPCEntity npc) {
        if (!arrived) {
            approachTicks++;
            if (npc.distanceToSqr(workplace.getX(), workplace.getY(), workplace.getZ()) <= 9.0) {
                arrived = true;
            } else if (npc.getNavigation().isDone() && approachTicks > 20) {
                npc.setLastActionOutcome("could not reach the workplace");
                ticksRemaining = 0;
                return;
            }
        }
        if (arrived && actionCooldown-- <= 0) {
            performWork(npc);
            npc.getNeeds().onWorkTick();
            actionCooldown = 40;
        }
        ticksRemaining--;
    }

    /** Autonomous work has no player participant, even during a TRADE goal. */
    private void performWork(AINPCEntity npc) {
        if (!(npc.level() instanceof ServerLevel level) || npc.isTrading()) return;
        switch (npc.getProfession()) {
            case FARMER -> farm(npc, level);
            case MERCHANT -> makeBreadFromWheat(npc);
            case BLACKSMITH -> repairOwnTool(npc);
            case LIBRARIAN -> craftOwnBook(npc);
            case EXPLORER -> gather(npc);
            default -> npc.setLastActionOutcome("worked; no profession action available");
        }
    }

    private void farm(AINPCEntity npc, ServerLevel level) {
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            npc.setLastActionOutcome("left the farm unchanged because mob griefing is disabled");
            return;
        }
        BlockPos emptyPlot = null;
        for (BlockPos pos : BlockPos.withinManhattan(npc.blockPosition(), 4, 2, 4)) {
            if (pos.distToCenterSqr(npc.position()) > 16 || !level.hasChunkAt(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (state.is(Blocks.FARMLAND) && emptyPlot == null && level.getBlockState(pos.above()).isAir()) {
                emptyPlot = pos.above();
                continue;
            }
            if (!(state.getBlock() instanceof CropBlock crop) || !crop.isMaxAge(state)) continue;
            Item produce = cropProduce(state);
            if (produce == null) continue;

            // Both products must fit at once. Leave the crop intact if either cannot fit.
            InventoryPlan harvest = new InventoryPlan(npc.getInventory());
            if (harvest.insert(new ItemStack(produce)) != 1
                || (state.is(Blocks.WHEAT) && harvest.insert(new ItemStack(Items.WHEAT_SEEDS)) != 1)) {
                npc.setLastActionOutcome("found mature crops but inventory was full");
                return;
            }
            if (!updatePlot(level, pos, state, crop.getStateForAge(0), harvest)) {
                npc.setLastActionOutcome("could not harvest this crop");
                return;
            }
            int stored = VillageStorage.depositFarmGoods(npc);
            int day = (int) (level.getOverworldClockTime() / 24000);
            npc.remember(day, "Harvested and replanted crops at the farm", 35);
            npc.advanceLongTermGoal(3);
            npc.setLastActionOutcome(stored > 0
                ? "harvested crops and stored " + stored + " item(s) in the village pantry"
                : "harvested and replanted crops");
            return;
        }

        if (emptyPlot == null) {
            npc.setLastActionOutcome("worked at the farm; no mature crops or empty plots found");
            return;
        }
        InventoryPlan planting = new InventoryPlan(npc.getInventory());
        for (Item seed : List.of(Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS)) {
            if (planting.take(seed, 1).isEmpty()) continue;
            BlockState original = level.getBlockState(emptyPlot);
            BlockState crop = plantingBlock(seed).defaultBlockState();
            if (!original.isAir() || !updatePlot(level, emptyPlot, original, crop, planting)) {
                npc.setLastActionOutcome("could not plant this plot");
                return;
            }
            int day = (int) (level.getOverworldClockTime() / 24000);
            npc.remember(day, "Planted crops at the farm", 30);
            npc.advanceLongTermGoal(2);
            npc.setLastActionOutcome("planted crops at the farm");
            return;
        }
        npc.setLastActionOutcome("found empty farmland but had no seeds to plant");
    }

    private static boolean updatePlot(ServerLevel level, BlockPos pos, BlockState original,
                                      BlockState replacement, InventoryPlan inventory) {
        if (!level.setBlock(pos, replacement, Block.UPDATE_ALL)) return false;
        boolean committed = false;
        try {
            committed = InventoryPlan.commit(inventory);
            return committed;
        } finally {
            if (!committed && level.getBlockState(pos) == replacement) {
                level.setBlock(pos, original, Block.UPDATE_ALL);
            }
        }
    }

    private static Block plantingBlock(Item seed) {
        if (seed == Items.CARROT) return Blocks.CARROTS;
        if (seed == Items.POTATO) return Blocks.POTATOES;
        if (seed == Items.BEETROOT_SEEDS) return Blocks.BEETROOTS;
        return Blocks.WHEAT;
    }

    private static Item cropProduce(BlockState state) {
        if (state.is(Blocks.CARROTS)) return Items.CARROT;
        if (state.is(Blocks.POTATOES)) return Items.POTATO;
        if (state.is(Blocks.BEETROOTS)) return Items.BEETROOT;
        if (state.is(Blocks.WHEAT)) return Items.WHEAT;
        return null;
    }

    public record ServiceResult(boolean success, String message) {}

    /** Execute exactly one player-requested service on the server thread. Never schedule a repeat. */
    public static ServiceResult acceptService(AINPCEntity npc, ServerPlayer player) {
        if (npc == null || player == null || !npc.isAlive() || npc.isRemoved() || npc.isBaby()
            || npc.isNoAi() || npc.isPassenger() || npc.isSleeping() || npc.isTrading() || npc.isInConversation()
            || !player.isAlive() || player.isRemoved() || player.hasDisconnected()
            || player.isSpectator() || player.isSleeping() || player.isChangingDimension()
            || player.containerMenu != player.inventoryMenu) {
            return new ServiceResult(false, "Service unavailable. Close any open menu and try again when the villager is free.");
        }
        if (!(npc.level() instanceof ServerLevel level) || player.level() != level
            || npc.distanceToSqr(player) > 16) {
            return new ServiceResult(false, "Move within four blocks of the villager to request a service.");
        }

        return switch (npc.getProfession()) {
            case MERCHANT -> trade(npc, player);
            case BLACKSMITH -> repair(npc, player);
            case LIBRARIAN -> craftBook(npc, player);
            default -> new ServiceResult(false, "This villager offers no player service.");
        };
    }

    private static ServiceResult trade(AINPCEntity npc, ServerPlayer player) {
        InventoryPlan customer = new InventoryPlan(player.getInventory());
        InventoryPlan merchant = new InventoryPlan(npc.getInventory());
        var payment = customer.take(Items.EMERALD, 1);
        if (payment.isEmpty()) return new ServiceResult(false, "You need one emerald for two bread.");
        var goods = merchant.take(Items.BREAD, 2);
        if (goods.isEmpty()) return new ServiceResult(false, "The merchant needs two bread in stock.");
        if (!merchant.insertAll(payment) || !customer.insertAll(goods)) {
            return new ServiceResult(false, "There is too little room for this trade.");
        }
        if (!InventoryPlan.commit(customer, merchant)) return new ServiceResult(false, "The trade could not be completed.");
        recordWork(npc, "Traded an emerald for bread with " + player.getScoreboardName(), player);
        return new ServiceResult(true, "Traded one emerald for two bread.");
    }

    private static ServiceResult repair(AINPCEntity npc, ServerPlayer player) {
        var inventory = player.getInventory();
        int slot = inventory.getSelectedSlot();
        InventoryPlan plan = new InventoryPlan(inventory);
        if (!plan.repair(slot)) return new ServiceResult(false, "Hold a damaged item and bring one iron ingot.");
        if (!InventoryPlan.commit(plan)) return new ServiceResult(false, "The repair could not be completed.");
        String name = inventory.getItem(slot).getHoverName().getString();
        recordWork(npc, "Repaired " + name + " for " + player.getScoreboardName(), player);
        return new ServiceResult(true, "Repaired " + name + " for one iron ingot.");
    }

    private static ServiceResult craftBook(AINPCEntity npc, ServerPlayer player) {
        if (!makeBook(player.getInventory())) return new ServiceResult(false, "You need three paper, one leather and room for a book.");
        recordWork(npc, "Crafted a book for " + player.getScoreboardName(), player);
        return new ServiceResult(true, "Crafted one book from three paper and one leather.");
    }

    private static boolean makeBook(Container inventory) {
        InventoryPlan plan = new InventoryPlan(inventory);
        return !plan.take(Items.PAPER, 3).isEmpty() && !plan.take(Items.LEATHER, 1).isEmpty()
            && plan.insert(new ItemStack(Items.BOOK)) == 1 && InventoryPlan.commit(plan);
    }

    private void makeBreadFromWheat(AINPCEntity npc) {
        int needed = Math.max(0, 2 - npc.getInventory().countItem(Items.BREAD));
        int loaves = Math.min(needed, npc.getInventory().countItem(Items.WHEAT) / 3);
        if (loaves <= 0) {
            npc.setLastActionOutcome("waited at the market for a customer");
            return;
        }
        InventoryPlan plan = new InventoryPlan(npc.getInventory());
        if (plan.take(Items.WHEAT, loaves * 3).isEmpty()
            || plan.insert(new ItemStack(Items.BREAD, loaves)) != loaves || !InventoryPlan.commit(plan)) {
            npc.setLastActionOutcome("could not make room for baked bread");
            return;
        }
        recordWork(npc, "Baked " + loaves + " bread from village wheat");
        npc.setLastActionOutcome("baked bread from wheat for the market");
    }

    private void repairOwnTool(AINPCEntity npc) {
        var inventory = npc.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack tool = inventory.getItem(slot);
            if (!tool.isDamageableItem() || tool.getDamageValue() <= 0) continue;
            InventoryPlan plan = new InventoryPlan(inventory);
            if (!plan.repair(slot) || !InventoryPlan.commit(plan)) {
                npc.setLastActionOutcome("could not repair a damaged tool with available iron");
                return;
            }
            recordWork(npc, "Repaired own " + tool.getHoverName().getString());
            npc.setLastActionOutcome("repaired own equipment");
            return;
        }
        npc.setLastActionOutcome("worked at the forge; no damaged tool needed repair");
    }

    private void craftOwnBook(AINPCEntity npc) {
        if (!makeBook(npc.getInventory())) {
            npc.setLastActionOutcome("needed bookmaking supplies or inventory space");
            return;
        }
        recordWork(npc, "Crafted a book from library materials");
        npc.setLastActionOutcome("crafted a book from own materials");
    }

    private void gather(AINPCEntity npc) {
        ItemStack gathered = VillageStorage.gather(npc);
        if (gathered.isEmpty()) {
            npc.setLastActionOutcome("found nothing available to gather or inventory was full");
            return;
        }
        String name = gathered.getHoverName().getString();
        recordWork(npc, "Gathered " + name);
        npc.setLastActionOutcome("gathered " + name);
    }

    private static void recordWork(AINPCEntity npc, String event) {
        int day = (int) (npc.level().getOverworldClockTime() / 24000);
        npc.remember(day, event, 35);
        NPCScheduler.get().broadcast(npc, event);
        npc.advanceLongTermGoal(3);
    }

    private static void recordWork(AINPCEntity npc, String event, ServerPlayer player) {
        recordWork(npc, event);
        npc.setLastActionOutcome(event);
        String id = player.getUUID().toString();
        Relationship relation = npc.getRelationship(id);
        npc.addOrUpdateRelationship(relation == null
            ? Relationship.withPlayer(id, player.getScoreboardName()).withChange(2)
            : relation.withChange(1));
        npc.getNeeds().onSocialInteraction();
    }

    @Override
    public boolean isComplete(AINPCEntity npc) {
        return ticksRemaining <= 0;
    }
}
