package com.beyondtrading.npc.goal;

import com.beyondtrading.entity.AINPCEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.properties.BedPart;

/** Approach only a claimed bed. Vanilla SleepInBed owns occupancy, LAST_SLEPT and waking. */
public class SleepGoal extends NPCGoal {
    private BlockPos home;

    public SleepGoal() {
        super(GoalType.SLEEP, 600);
    }

    @Override
    public void start(AINPCEntity npc) {
        npc.clearFollowTarget();
        home = claimedHome(npc);
        if (home == null || !usable(npc)) {
            ticksRemaining = 0;
            npc.setLastActionOutcome("could not sleep; no usable claimed bed");
            return;
        }
        npc.getNavigation().moveTo(home.getX(), home.getY(), home.getZ(), 0.6);
    }

    @Override
    public void tick(AINPCEntity npc) {
        ticksRemaining--;
        if (ticksRemaining % 20 != 0) return;
        if (!home.equals(claimedHome(npc)) || !usable(npc)) {
            npc.setLastActionOutcome("claimed bed became unavailable");
            ticksRemaining = 0;
        } else if (npc.getNavigation().isDone() && npc.distanceToSqr(
                home.getX(), home.getY(), home.getZ()) > 9.0) {
            npc.setLastActionOutcome("could not reach home to sleep");
            ticksRemaining = 0;
        }
    }

    private BlockPos claimedHome(AINPCEntity npc) {
        return npc.getBrain().getMemory(MemoryModuleType.HOME)
            .filter(pos -> pos.dimension().equals(npc.level().dimension()))
            .map(GlobalPos::pos).orElse(null);
    }

    private boolean usable(AINPCEntity npc) {
        var level = npc.level();
        if (level.getOverworldClockTime() % 24000 < 13000 || !level.hasChunkAt(home)) return false;
        var state = level.getBlockState(home);
        return state.getBlock() instanceof BedBlock && state.getValue(BedBlock.PART) == BedPart.HEAD
            && !state.getValue(BedBlock.OCCUPIED) && level.getBlockState(home.above()).isAir();
    }

    @Override
    public boolean isComplete(AINPCEntity npc) {
        return ticksRemaining <= 0 || npc.isSleeping()
            || npc.level().getOverworldClockTime() % 24000 < 13000;
    }
}
