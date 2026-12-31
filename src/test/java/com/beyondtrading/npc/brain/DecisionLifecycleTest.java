package com.beyondtrading.npc.brain;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.llm.LLMInterface;
import com.beyondtrading.llm.LLMResponse;
import com.beyondtrading.llm.WorldContext;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.goal.GoalType;
import com.beyondtrading.npc.goal.SocializeGoal;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.SleepInBed;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.properties.BedPart;
import com.beyondtrading.npc.goal.SleepGoal;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DecisionLifecycleTest {
    private final AINPCEntity npc = mock(AINPCEntity.class);
    private final ServerLevel level = mock(ServerLevel.class);
    private final LLMInterface client = mock(LLMInterface.class);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private NPCBrain brain;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        var server = mock(MinecraftServer.class);
        doAnswer(call -> callbacks.add(call.getArgument(0))).when(server).execute(any(Runnable.class));
        when(level.getServer()).thenReturn(server);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        doReturn(mock(Brain.class)).when(npc).getBrain();
        when(npc.level()).thenReturn(level);
        when(npc.isAlive()).thenReturn(true);
        when(npc.getUUID()).thenReturn(new UUID(0, 300));
        when(npc.getBoundingBox()).thenReturn(new AABB(BlockPos.ZERO));
        when(npc.getNpcName()).thenReturn("Alex");
        when(npc.getLastActionOutcome()).thenReturn("idle");
        when(npc.getProfession()).thenReturn(Profession.MERCHANT);
        when(npc.getNeeds()).thenReturn(new NPCNeeds());
        when(npc.getNavigation()).thenReturn(mock(PathNavigation.class));
        brain = new NPCBrain(npc, client);
    }

    @Test
    void oldCompletionCannotCancelForcedWorkOrClearANewerRequest() {
        var old = new CompletableFuture<Optional<LLMResponse>>();
        var replacement = new CompletableFuture<Optional<LLMResponse>>();
        when(client.chatAsync(anyList(), eq(false))).thenReturn(old).thenReturn(replacement);
        try (var world = mockStatic(WorldContext.class)) {
            world.when(() -> WorldContext.build(npc)).thenReturn("village");
            assertTrue(brain.requestDecisionNow());
            old.complete(Optional.of(new LLMResponse("STAND_STILL", "obsolete")));
            assertTrue(brain.forceAction("GO_TO_WORK"));
            assertTrue(brain.requestDecisionNow());
            callbacks.remove().run();
            assertEquals(GoalType.WORK, brain.getCurrentGoal().getType());
            assertFalse(brain.requestDecisionNow());
            brain.interrupt();
            assertTrue(replacement.isCancelled());
            callbacks.remove().run();
            verify(npc, never()).markDecisionObserved();
        }
    }

    @Test
    void unclaimedBedRequiresNoBlockScanAndSearchDoesNotRepeat() {
        when(npc.getHomePos()).thenReturn(BlockPos.ZERO);
        when(level.getOverworldClockTime()).thenReturn(16000L);
        npc.getNeeds().setValues(80, 0, 80, 80);
        for (int i = 0; i < 200; i++) brain.tick();
        verify(npc.getBrain(), times(1)).getMemory(MemoryModuleType.HOME);
        verify(level, never()).getBlockState(any());
        verify(npc, never()).startSleeping(any());
        verifyNoInteractions(client);
    }

    @Test
    void onlyTheOwnerApproachesAndVanillaRecordsSleep() throws Exception {
        when(level.getOverworldClockTime()).thenReturn(16000L);
        when(level.hasChunkAt(BlockPos.ZERO)).thenReturn(true);
        var bed = Blocks.BED.red().defaultBlockState().setValue(BedBlock.PART, BedPart.HEAD);
        when(level.getBlockState(BlockPos.ZERO)).thenReturn(bed);
        when(level.getBlockState(BlockPos.ZERO.above())).thenReturn(Blocks.AIR.defaultBlockState());
        var neighbor = mock(AINPCEntity.class);
        doReturn(mock(Brain.class)).when(neighbor).getBrain();
        when(neighbor.level()).thenReturn(level);
        when(neighbor.getHomePos()).thenReturn(BlockPos.ZERO);
        var otherGoal = new SleepGoal();
        otherGoal.start(neighbor);
        assertTrue(otherGoal.isComplete(neighbor));
        verify(neighbor, never()).getNavigation();
        when(npc.getBrain().getMemory(MemoryModuleType.HOME))
            .thenReturn(Optional.of(GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO)));
        var goal = new SleepGoal();
        goal.start(npc);
        assertFalse(goal.isComplete(npc));
        goal.tick(npc);
        verify(npc, never()).startSleeping(any());
        var start = SleepInBed.class.getDeclaredMethod("start", ServerLevel.class, LivingEntity.class, long.class);
        start.setAccessible(true);
        start.invoke(new SleepInBed(), level, npc, 16000L);
        verify(npc).startSleeping(BlockPos.ZERO);
        verify(npc.getBrain()).setMemory(MemoryModuleType.LAST_SLEPT, 16000L);
    }

    @Test
    void invalidNeighborCannotReceiveSocialProgressOrWrites() {
        var neighbor = mock(AINPCEntity.class);
        when(level.getEntitiesOfClass(eq(AINPCEntity.class), any(), any())).thenReturn(List.of(neighbor));
        var goal = new SocializeGoal();
        when(neighbor.isAlive()).thenReturn(true);
        when(neighbor.level()).thenReturn(level);
        goal.start(npc);
        when(neighbor.isAlive()).thenReturn(false);
        goal.tick(npc);
        assertTrue(goal.isComplete(npc));
        verify(neighbor, never()).saveToDisk();
        verify(neighbor, never()).advanceLongTermGoal(anyInt());
        verify(npc, never()).addOrUpdateRelationship(any());
    }

    @Test
    void aPendingGreetingBlocksForcedActionsUntilConversationEnds() {
        brain.pause();
        when(npc.isInConversation()).thenReturn(true);
        assertFalse(brain.forceAction("GO_TO_WORK"));
        assertNull(brain.getCurrentGoal());
        assertTrue(brain.applyExternalAction("STAND_STILL"));
        brain.resume();
        when(npc.isInConversation()).thenReturn(false);
        assertTrue(brain.forceAction("GO_TO_WORK"));
        assertEquals(GoalType.WORK, brain.getCurrentGoal().getType());
    }
}
