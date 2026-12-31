package com.beyondtrading.npc;

import com.beyondtrading.npc.data.AgentText;
import com.beyondtrading.entity.AINPCEntity;
import com.beyondtrading.npc.data.NPCMemory;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

public class NPCSession {
    private static final int MAX_HISTORY_TURNS = 12;
    private static final int MAX_HISTORY_CHARS = 6_000;
    private static final int MAX_MESSAGE_CHARS = 1_200;
    // Identity only. Pending chat filters must never retain the session or game objects.
    final Object route = new Object();
    private final AINPCEntity npc;
    private final ServerPlayer player;
    private final NPCMemory memory;
    private final List<String[]> history;
    private final LongSupplier clock;
    private long lastActivity;
    private CompletableFuture<?> pending;

    NPCSession(AINPCEntity npc, ServerPlayer player, LongSupplier clock) {
        this.npc = npc;
        this.player = player;
        this.memory = npc.getMemory();
        this.history = new ArrayList<>();
        this.clock = clock;
        touch();
    }

    public AINPCEntity getNpc() { return npc; }
    public ServerPlayer getPlayer() { return player; }
    public NPCMemory getMemory() { return memory; }
    boolean expired() { return clock.getAsLong() - lastActivity >= 120_000_000_000L; }
    private void touch() { lastActivity = clock.getAsLong(); }

    void beginResponse(CompletableFuture<?> request) {
        pending = request;
        touch();
    }

    void endResponse() { pending = null; }
    boolean isResponseInFlight() { return pending != null; }

    void cancel() {
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    public void addTurn(String playerMsg, String npcResponse) {
        history.add(new String[]{clip(playerMsg), clip(npcResponse)});
        if (history.size() > MAX_HISTORY_TURNS) {
            history.remove(0);
        }
        touch();
    }

    public String formatHistory() {
        if (history.isEmpty()) return "";
        List<String> selected = new ArrayList<>();
        int chars = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            String[] turn = history.get(i);
            StringBuilder turnText = new StringBuilder();
            if (turn[0] != null && !turn[0].isBlank()) {
                turnText.append("Player: ").append(turn[0]).append("\n");
            }
            turnText.append("You: ").append(turn[1]).append("\n");
            if (chars + turnText.length() > MAX_HISTORY_CHARS && !selected.isEmpty()) break;
            selected.add(turnText.toString());
            chars += turnText.length();
        }
        java.util.Collections.reverse(selected);
        StringBuilder sb = new StringBuilder("Conversation history:\n");
        if (selected.size() < history.size()) sb.append("[earlier turns omitted]\n");
        selected.forEach(sb::append);
        return sb.toString();
    }

    private static String clip(String text) {
        return AgentText.compact(text, MAX_MESSAGE_CHARS);
    }
}
