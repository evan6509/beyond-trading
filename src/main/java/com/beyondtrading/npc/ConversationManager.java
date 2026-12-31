package com.beyondtrading.npc;

import com.beyondtrading.npc.data.AgentText;
import com.beyondtrading.BeyondTradingMod;
import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.llm.LLMInterface;
import com.beyondtrading.llm.LLMResponse;
import com.beyondtrading.llm.PromptContext;
import com.beyondtrading.llm.WorldContext;
import com.beyondtrading.npc.behavior.NPCAction;
import com.beyondtrading.npc.data.NPCData;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.data.Relationship;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.chat.SignedMessageBody;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Locale;
import java.util.HashMap;
import java.util.function.LongSupplier;

public class ConversationManager {
    private static final ConversationManager INSTANCE = new ConversationManager(new LLMInterface(), System::nanoTime);
    private static final double MAX_DISTANCE = 15.0;
    // All access, including prompt construction and callback delivery, is on the server thread.
    private final Map<UUID, NPCSession> sessions = new HashMap<>();
    // SignedMessageBody survives decoration and filtering by identity in 26.2.
    // Weak identity keys release failed or abandoned filter requests without a timeout.
    private final Map<SignedMessageBody, Object> privateRoutes =
        new com.google.common.collect.MapMaker().weakKeys().makeMap();
    private final LLMInterface llm;
    private final LongSupplier clock;

    ConversationManager(LLMInterface llm, LongSupplier clock) {
        this.llm = llm;
        this.clock = clock;
    }

    public static ConversationManager get() { return INSTANCE; }

    public void engage(ServerPlayer player, AINPCEntity npc) {
        if (!available(player, npc)) return;
        NPCSession previous = sessions.get(player.getUUID());
        if (previous != null && previous.getNpc() == npc && previous.getPlayer() == player
            && !previous.expired()) {
            request(previous, null);
            return;
        }
        if (previous != null) close(previous, previous.getPlayer() == player);
        if (npc.isInConversation()) {
            player.sendSystemMessage(Component.literal(
                "§7[" + npc.getNpcName() + " is already talking to someone else]"));
            return;
        }

        npc.setLastPlayerInteracted(player);
        npc.getNPCBrain().interrupt();
        npc.clearFollowTarget();
        npc.setInConversation(true);
        NPCSession session = new NPCSession(npc, player, clock);
        sessions.put(player.getUUID(), session);
        player.sendSystemMessage(Component.literal(
            "§e[You are now talking to " + npc.getNpcName() + " — type in chat]"));

        if (npc.getRelationship(player.getUUID().toString()) == null) {
            int day = (int) (npc.level().getOverworldClockTime() / 24000);
            npc.remember(day, "Met " + player.getScoreboardName(), 80);
        }
        updatePlayerRelationship(npc, player, 5);
        npc.getNeeds().onSocialInteraction();
        npc.saveToDisk();
        request(session, null);
    }

    private static boolean available(ServerPlayer player, AINPCEntity npc) {
        return player.isAlive() && !player.hasDisconnected() && !player.isRemoved()
            && npc.isAlive() && !npc.isRemoved() && !npc.isTrading() && !npc.isSleeping()
            && player.level() == npc.level() && player.distanceToSqr(npc) <= MAX_DISTANCE * MAX_DISTANCE;
    }

    private boolean valid(NPCSession session) {
        var player = session.getPlayer();
        if (sessions.get(player.getUUID()) != session) return false;
        if (!session.expired() && available(player, session.getNpc())) return true;
        close(session, true);
        return false;
    }

    private void request(NPCSession session, String message) {
        var player = session.getPlayer();
        var npc = session.getNpc();
        if (session.isResponseInFlight()) {
            player.sendSystemMessage(Component.literal("§7[" + npc.getNpcName() + " is still thinking...]"));
            return;
        }
        if (message != null) {
            player.sendSystemMessage(Component.literal("§7[You to " + npc.getNpcName() + "] " + message));
        }
        var server = ((ServerLevel) player.level()).getServer();
        var prompt = buildMessages(session, message == null ? "Hello!" : message, message == null);
        var request = llm.chatAsync(prompt, true);
        session.beginResponse(request);
        request.whenComplete((response, error) -> server.execute(() -> {
            // Validate before clearing/touching the request. A late reply must never renew a session.
            if (!valid(session)) return;
            session.endResponse();
            if (error == null && response.isPresent()) {
                handleResponse(session, response.get(), message);
            } else {
                handleResponseFailure(session, message,
                    "§c[" + npc.getNpcName() + " could not respond right now...]");
            }
        }));
    }

    public void disengage(ServerPlayer player) {
        var session = sessions.get(player.getUUID());
        if (session != null && session.getPlayer() == player) close(session, true);
    }

    public void disconnect(ServerPlayer player) {
        var session = sessions.get(player.getUUID());
        if (session != null && session.getPlayer() == player) close(session, false);
    }

    public void unload(AINPCEntity npc) {
        if (!npc.isInConversation()) return;
        for (var session : List.copyOf(sessions.values())) {
            if (session.getNpc() == npc) close(session, true);
        }
    }

    private void close(NPCSession session, boolean notify) {
        var player = session.getPlayer();
        if (!sessions.remove(player.getUUID(), session)) return;
        session.cancel();
        session.getNpc().setInConversation(false);
        if (notify && !player.hasDisconnected() && !player.isRemoved()) {
            player.sendSystemMessage(Component.literal(
                "§7[Conversation with " + session.getNpc().getNpcName() + " ended. Chat is public again.]"));
        }
    }

    public boolean isEngaged(ServerPlayer player) {
        var session = sessions.get(player.getUUID());
        return session != null && session.getPlayer() == player;
    }

    public void clear() {
        for (var session : List.copyOf(sessions.values())) close(session, false);
    }

    public void captureRoute(ServerPlayer player, PlayerChatMessage message) {
        var session = sessions.get(player.getUUID());
        if (session != null) privateRoutes.put(message.signedBody(), session.route);
    }

    public boolean handleChat(ServerPlayer player, PlayerChatMessage message) {
        Object route = privateRoutes.get(message.signedBody());
        if (route == null) return false;
        var session = sessions.get(player.getUUID());
        if (session == null || session.route != route) return true;
        return handleChat(player, message.signedContent());
    }

    boolean handleChat(ServerPlayer player, String message) {
        NPCSession session = sessions.get(player.getUUID());
        if (session == null) return false;
        // Consume the last private packet even if the player just crossed a boundary.
        if (session.getPlayer() != player || !valid(session)) return true;
        String normalized = message.strip().toLowerCase(Locale.ROOT);
        if (normalized.equals("bye") || normalized.equals("goodbye")
            || normalized.equals("exit") || normalized.equals("leave")) {
            disengage(player);
        } else {
            request(session, message);
        }
        return true;
    }

    private void handleResponse(NPCSession session, LLMResponse response, String playerMessage) {
        ServerPlayer player = session.getPlayer();
        AINPCEntity npc = session.getNpc();
        MinecraftServer server = ((ServerLevel) player.level()).getServer();

        player.sendSystemMessage(Component.literal(
            "§e[" + npc.getNpcName() + "] " + response.dialogue()));
        session.addTurn(playerMessage, response.dialogue());

        if (playerMessage != null && !playerMessage.isBlank()) {
            int day = (int) (server.overworld().getOverworldClockTime() / 24000);
            npc.remember(day, "Conversation with [" + player.getUUID() + "] " + player.getScoreboardName() + ": "
                + summarize(playerMessage) + " -> " + summarize(response.dialogue()), 45);
        }

        npc.getNPCBrain().applyExternalAction(response.action());
        updatePlayerRelationship(npc, player, 1);
        npc.getNeeds().onSocialInteraction();

        String action = response.action();
        if (response.hasAction()) {
            int day = (int) (server.overworld().getOverworldClockTime() / 24000);
            String summary = NPCAction.parse(action)
                .map(parsed -> "During conversation chose " + parsed.name())
                .orElse(null);
            if (summary != null) {
                npc.remember(day, summary, 60);
                BeyondTradingMod.LOGGER.info("{} {} (day {})", npc.getNpcName(), summary.toLowerCase(), day);
            }
        }
        npc.saveToDisk();
    }

    /** Preserve the interaction even when the local model is unavailable. */
    private void handleResponseFailure(NPCSession session, String playerMessage,
                                       String userFacingMessage) {
        ServerPlayer player = session.getPlayer();
        AINPCEntity npc = session.getNpc();

        player.sendSystemMessage(Component.literal(userFacingMessage));
        if (playerMessage == null || playerMessage.isBlank()) return;

        int day = (int) (((ServerLevel) npc.level()).getServer()
            .overworld().getOverworldClockTime() / 24000);
        npc.remember(day, "Conversation with [" + player.getUUID() + "] " + player.getScoreboardName()
            + " (no answer): " + summarize(playerMessage), 25);
        session.addTurn(playerMessage, "[no response]");
        updatePlayerRelationship(npc, player, 1);
        npc.getNeeds().onSocialInteraction();
        npc.saveToDisk();
    }

    private String summarize(String text) {
        return AgentText.compact(text, 120);
    }

    private void updatePlayerRelationship(AINPCEntity npc, ServerPlayer player, int familiarityDelta) {
        String id = player.getUUID().toString();
        Relationship current = npc.getRelationship(id);
        if (current == null) {
            npc.addOrUpdateRelationship(Relationship.withPlayer(id, player.getScoreboardName())
                .withChange(familiarityDelta));
        } else {
            npc.addOrUpdateRelationship(current.withChange(familiarityDelta));
        }
    }

    public void tick() {
        if (!sessions.isEmpty()) List.copyOf(sessions.values()).forEach(this::valid);
    }

    private List<Map<String, String>> buildMessages(NPCSession session,
                                                     String message, boolean isGreeting) {
        AINPCEntity npc = session.getNpc();
        ServerPlayer player = session.getPlayer();
        NPCData data = npc.getNpcData();
        Profession prof = npc.getProfession();

        String context = !isGreeting
            ? WorldContext.build(player) + "\n\nYour local villager view:\n" + WorldContext.build(npc)
            : "You just met this player.";
        String personality = data != null && data.traits() != null
            ? String.join(", ", data.traits()) : "friendly";
        String professionDesc = prof != Profession.NONE
            ? "a " + prof.displayName().toLowerCase()
            : "a villager";

        Relationship playerRelationship = npc.getRelationship(player.getUUID().toString());
        String relationship = playerRelationship == null ? "new acquaintance"
            : playerRelationship.type() + ", familiarity " + playerRelationship.familiarity()
                + "/100";

        String instructions = "You are " + npc.getNpcName()
            + ", a " + personality + " " + professionDesc + ".\n\n"
            + "Available actions: GO_HOME, GO_TO_WORK, TRADE, SLEEP, EAT, WANDER, SOCIALIZE, COORDINATE, "
            + "HELP_PLAYER, FOLLOW_PLAYER, RESTOCK_MATERIALS, STAND_STILL. "
            + "Use STAND_STILL for ordinary conversation.\n"
            + "Respond with JSON only: {\"action\": \"...\", \"dialogue\": \"...\"}\n\n"
            + "Be natural and concise, but keep your identity and remembered relationship consistent.";

        String contextText = PromptContext.compose(PromptContext.CONVERSATION_TOKEN_BUDGET, List.of(
            new PromptContext.Section("Identity", "name " + npc.getNpcName()
                + ", traits " + personality + ", profession " + professionDesc, 100),
            new PromptContext.Section("Current situation", context, 94),
            new PromptContext.Section("Needs", npc.getNeeds().formatForPrompt(), 90),
            new PromptContext.Section("Relationship with this player", relationship, 88),
            new PromptContext.Section("Long-term goal", npc.getLongTermGoal(), 80),
            new PromptContext.Section("Conversation history", session.formatHistory(), 75),
            new PromptContext.Section("Memories", session.getMemory().formatForPrompt(
                (int) (npc.level().getOverworldClockTime() / 24000), player.getUUID()), 60)
        ));

        return List.of(
            Map.of("role", "system", "content", instructions + "\n\n" + contextText),
            Map.of("role", "user", "content", message)
        );
    }
}
