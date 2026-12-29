package com.beyondtrading.npc.goal;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.npc.schedule.VillageStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

public class RestockGoal extends NPCGoal {
    private boolean arrived;
    private boolean performed;
    private int approachTicks;
    private BlockPos workplace;

    public RestockGoal() {
        super(GoalType.RESTOCK_MATERIALS, 300);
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
        performed = false;
    }

    @Override
    public void tick(AINPCEntity npc) {
        if (!arrived) {
            approachTicks++;
            if (npc.distanceToSqr(workplace.getX(), workplace.getY(), workplace.getZ()) <= 9.0) {
                arrived = true;
            } else if (npc.getNavigation().isDone() && approachTicks > 20) {
                npc.setLastActionOutcome("could not reach the workplace to restock");
                ticksRemaining = 0;
                return;
            }
        }
        if (arrived && !performed) {
            boolean restocked = restock(npc);
            if (!restocked) {
                npc.setLastActionOutcome("checked for supplies; no accessible materials found");
            } else if (npc.getNeeds().hungerIsCritical()
                && npc.getInventory().hasAnyMatching(VillageStorage::isFood)) {
                // Return control to the emergency policy as soon as food is available.
                npc.setLastActionOutcome("restocked food; ready to eat");
                ticksRemaining = 0;
            }
            performed = true;
        }
        ticksRemaining--;
    }

    private boolean restock(AINPCEntity npc) {
        if (!(npc.level() instanceof ServerLevel level)) return false;
        ItemStack supply = VillageStorage.restock(npc);
        boolean fromGround = supply.isEmpty();
        if (fromGround) supply = VillageStorage.gather(npc);
        if (supply.isEmpty()) return false;

        String name = supply.getHoverName().getString();
        String outcome = fromGround ? "picked up " + name + " to restock" : "restocked " + name;
        npc.setLastActionOutcome(outcome);
        npc.advanceLongTermGoal(1);
        int day = (int) (level.getOverworldClockTime() / 24000);
        npc.remember(day, fromGround ? "Picked up " + name + " from the ground" : "Restocked " + name, 25);
        return true;
    }

    @Override
    public boolean isComplete(AINPCEntity npc) {
        return ticksRemaining <= 0;
    }
}
