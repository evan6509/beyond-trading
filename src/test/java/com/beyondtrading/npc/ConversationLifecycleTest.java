package com.beyondtrading.npc;

import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.llm.LLMInterface;
import com.beyondtrading.llm.LLMResponse;
import com.beyondtrading.llm.WorldContext;
import com.beyondtrading.npc.brain.NPCBrain;
import com.beyondtrading.npc.data.NPCMemory;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FilterMask;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationLifecycleTest {
    private final AtomicLong clock = new AtomicLong();
    private final ConcurrentLinkedQueue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
    private final CompletableFuture<Optional<LLMResponse>> greeting = new CompletableFuture<>();
    private final LLMInterface client = mock(LLMInterface.class);
    private final ConversationManager manager = new ConversationManager(client, clock::get);
    private final AINPCEntity npc = mock(AINPCEntity.class);
    private final NPCBrain brain = mock(NPCBrain.class);
    private final ServerPlayer player = mock(ServerPlayer.class);
    private final ServerLevel level = mock(ServerLevel.class);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp(@TempDir Path root) {
        var server = mock(MinecraftServer.class);
        when(level.getServer()).thenReturn(server);
        when(server.overworld()).thenReturn(level);
        doAnswer(call -> callbacks.add(call.getArgument(0))).when(server).execute(any(Runnable.class));
        when(player.getUUID()).thenReturn(UUID.randomUUID());
        when(player.level()).thenReturn(level);
        when(player.isAlive()).thenReturn(true);
        when(player.getScoreboardName()).thenReturn("Customer");
        when(npc.getUUID()).thenReturn(UUID.randomUUID());
        when(npc.getNpcName()).thenReturn("Alex");
        when(npc.getProfession()).thenReturn(Profession.MERCHANT);
        when(npc.getNPCBrain()).thenReturn(brain);
        when(npc.getNeeds()).thenReturn(new NPCNeeds());
        when(npc.getMemory()).thenReturn(new NPCMemory(UUID.randomUUID(), root));
        when(npc.getLongTermGoal()).thenReturn("Work");
        when(npc.level()).thenReturn(level);
        when(npc.isAlive()).thenReturn(true);
        when(client.chatAsync(anyList(), eq(true))).thenReturn(greeting);
        manager.engage(player, npc);
        assertTrue(manager.isEngaged(player));
        when(npc.isInConversation()).thenReturn(true);
    }

    private void reply() {
        greeting.complete(Optional.of(new LLMResponse("GO_TO_WORK", "hello")));
        callbacks.remove().run();
    }

    @Test
    void delayedFilterCannotRedirectPrivateMessagesAfterCloseOrReplacement() {
        var sent = PlayerChatMessage.unsigned(player.getUUID(), "private");
        manager.captureRoute(player, sent);
        var filtered = sent.withUnsignedContent(Component.literal("decorated")).filter(FilterMask.FULLY_FILTERED);
        assertSame(sent.signedBody(), filtered.signedBody());
        manager.unload(npc);
        assertTrue(manager.handleChat(player, filtered));
        var publicChat = PlayerChatMessage.unsigned(player.getUUID(), "public");
        manager.captureRoute(player, publicChat);
        when(npc.isInConversation()).thenReturn(false);
        when(client.chatAsync(anyList(), eq(true))).thenReturn(new CompletableFuture<>());
        manager.engage(player, npc);
        assertTrue(manager.handleChat(player, filtered));
        assertFalse(manager.handleChat(player, publicChat));
        verify(client, times(2)).chatAsync(anyList(), eq(true));
    }

    @Test
    void outOfRangeChatIsConsumedAndCancelsPendingGreeting() {
        when(player.distanceToSqr(npc)).thenReturn(226.0);
        assertTrue(manager.handleChat(player, "private"));
        assertTrue(greeting.isCancelled());
        assertFalse(manager.isEngaged(player));
        callbacks.remove().run();
        verify(brain, never()).applyExternalAction(any());
        assertFalse(manager.handleChat(player, "now public"));
    }

    @Test
    void playerChangingWorldAtIdenticalCoordinatesInvalidatesReply() {
        when(player.level()).thenReturn(mock(ServerLevel.class));
        reply();
        assertFalse(manager.isEngaged(player));
        verify(brain, never()).applyExternalAction(any());
        verify(npc, times(1)).saveToDisk();
    }

    @Test
    void lateReplyCannotExtendExpiredDeadline() {
        clock.set(120_000_000_000L);
        reply();
        assertFalse(manager.isEngaged(player));
        verify(brain, never()).applyExternalAction(any());
    }

    @Test
    void unloadCancelsAndReleasesVillagerEvenBeforeNextTick() {
        manager.unload(npc);
        verify(npc).setInConversation(false);
        assertTrue(greeting.isCancelled());
        assertFalse(manager.isEngaged(player));
    }

    @Test
    void disconnectedPlayerCannotReceiveQueuedReplyOrCloseReplacementSession() {
        greeting.complete(Optional.of(new LLMResponse("GO_TO_WORK", "obsolete")));
        manager.disconnect(player);
        var replacement = mock(ServerPlayer.class);
        UUID id = player.getUUID();
        when(replacement.getUUID()).thenReturn(id);
        when(replacement.isAlive()).thenReturn(true);
        when(replacement.level()).thenReturn(level);
        when(replacement.getScoreboardName()).thenReturn("Customer");
        when(npc.isInConversation()).thenReturn(false);
        when(client.chatAsync(anyList(), eq(true))).thenReturn(new CompletableFuture<>());
        manager.engage(replacement, npc);
        manager.disconnect(player);
        callbacks.remove().run();
        assertTrue(manager.isEngaged(replacement));
        verify(brain, never()).applyExternalAction(any());
    }

    @Test
    void promptUsesServerThreadAndCompletionWaitsForServerDispatch() throws Exception {
        reply();
        var answer = new CompletableFuture<Optional<LLMResponse>>();
        when(client.chatAsync(anyList(), eq(true))).thenReturn(answer);
        Thread serverThread = Thread.currentThread();
        try (var world = mockStatic(WorldContext.class)) {
            world.when(() -> WorldContext.build(player)).thenAnswer(call -> {
                assertSame(serverThread, Thread.currentThread());
                return "player view";
            });
            world.when(() -> WorldContext.build(npc)).thenAnswer(call -> {
                assertSame(serverThread, Thread.currentThread());
                return "village pantry";
            });
            assertTrue(manager.handleChat(player, "question"));
            world.verify(() -> WorldContext.build(npc), times(1));
            verify(client).chatAsync(argThat(messages ->
                messages.getFirst().get("content").contains("village pantry")), eq(true));
        }
        Thread.ofPlatform().start(() -> answer.complete(
            Optional.of(new LLMResponse("WANDER", "OK")))).join();
        verify(brain, never()).applyExternalAction("WANDER");
        callbacks.remove().run();
        verify(brain).applyExternalAction("WANDER");
    }
}
