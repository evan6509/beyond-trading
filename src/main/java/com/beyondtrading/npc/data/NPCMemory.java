package com.beyondtrading.npc.data;

import com.beyondtrading.BeyondTradingMod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NPCMemory {
    private static final int MAX_MEMORIES = 20;
    private static final Pattern MEMORY_PATTERN = Pattern.compile(
        "### Day (\\d+) — ([^\\r\\n]+)\\nImportance: (\\d+)/100",
        Pattern.MULTILINE
    );

    private final List<MemoryEntry> entries;
    private final Path file;
    private boolean dirty;
    private boolean saveBlocked;

    public NPCMemory(UUID npcUUID, Path worldDir) {
        this.entries = new ArrayList<>();
        this.file = worldDir.resolve("beyondtrading/memories/" + npcUUID + ".md");
        this.dirty = false;
        load();
    }

    private void load() {
        if (Files.notExists(file)) return;
        try {
            String content = Files.readString(file).replace("\r\n", "\n");
            if (!content.startsWith("# Memories\n")) throw new IOException("Unknown memory format");
            int end = "# Memories\n".length();
            Matcher m = MEMORY_PATTERN.matcher(content);
            while (m.find()) {
                if (!content.substring(end, m.start()).isBlank()) throw new IOException("Incomplete memory");
                end = m.end();
                entries.add(new MemoryEntry(
                    Integer.parseInt(m.group(1)), AgentText.compact(m.group(2), 240), Integer.parseInt(m.group(3))));
            }
            if (!content.substring(end).isBlank()) throw new IOException("Truncated memory file");
            int loadedCount = entries.size();
            Set<String> seen = new HashSet<>();
            entries.removeIf(entry -> !seen.add(eventKey(entry.day(), entry.event())));
            while (entries.size() > MAX_MEMORIES) evict();
            dirty = entries.size() != loadedCount;
        } catch (Exception e) {
            entries.clear();
            saveBlocked = true;
            BeyondTradingMod.LOGGER.warn("Preserving unreadable memories from {}", file, e);
        }
    }

    private void save() {
        try {
            StringBuilder sb = new StringBuilder("# Memories\n\n");
            for (MemoryEntry e : entries) {
                sb.append("### Day ").append(e.day()).append(" — ").append(e.event()).append("\n");
                sb.append("Importance: ").append(e.importance()).append("/100\n\n");
            }
            AgentFiles.replace(file, sb.toString());
            dirty = false;
        } catch (IOException e) {
            BeyondTradingMod.LOGGER.warn("Failed to save memories to {}", file, e);
        }
    }

    public synchronized void remember(int day, String event, int importance) {
        if (event == null || event.isBlank()) return;
        String normalized = AgentText.compact(event, 240);
        if (normalized.isBlank()) return;
        if (entries.stream().anyMatch(existing -> eventKey(existing.day(), existing.event())
            .equals(eventKey(day, normalized)))) {
            return;
        }
        entries.add(new MemoryEntry(day, normalized, Math.max(0, Math.min(100, importance))));
        if (entries.size() > MAX_MEMORIES) evict();
        dirty = true;
    }

    // File order breaks ties within a day. Keep the four newest observations even
    // in a village where every older meeting has a higher importance score.
    private void evict() {
        int today = entries.getLast().day();
        int victim = 0;
        for (int i = 1; i < entries.size() - 4; i++) {
            if (relevance(entries.get(i), today) < relevance(entries.get(victim), today)) victim = i;
        }
        entries.remove(victim);
    }

    public synchronized void flush() {
        if (dirty && !saveBlocked) save();
    }

    public synchronized String formatForPrompt() {
        int currentDay = entries.stream().mapToInt(MemoryEntry::day).max().orElse(0);
        return formatForPrompt(currentDay);
    }

    /** Select memories by salience and recency instead of importance alone. */
    public synchronized String formatForPrompt(int currentDay) {
        return formatForPrompt(currentDay, null);
    }

    public synchronized String formatForPrompt(int currentDay, UUID speaker) {
        // Legacy conversation entries have no reliable speaker identifier.
        String prefix = "Conversation with [" + speaker + "] ";
        var visible = entries.stream().filter(entry -> !entry.event().startsWith("Conversation with ")
            || (speaker != null && entry.event().startsWith(prefix))).toList();
        if (visible.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\nMemories:\n");
        var relevant = new ArrayList<>(visible.subList(Math.max(0, visible.size() - 4), visible.size()));
        visible.stream().filter(entry -> !relevant.contains(entry))
            .sorted(Comparator.comparingInt((MemoryEntry e) -> relevance(e, currentDay)).reversed())
            .limit(10 - relevant.size()).forEach(relevant::add);
        relevant.sort(Comparator.comparingInt((MemoryEntry e) -> relevance(e, currentDay)).reversed());
        for (MemoryEntry e : relevant) {
            sb.append("- Day ").append(e.day()).append(": ").append(e.event());
            sb.append(" (importance: ").append(e.importance()).append(")\n");
        }
        return sb.toString();
    }

    private int relevance(MemoryEntry entry, int currentDay) {
        int age = Math.max(0, currentDay - entry.day());
        int recency = Math.max(0, 30 - age) * 5;
        return entry.importance() + recency;
    }

    private static String eventKey(int day, String event) {
        return day + "\u0000" + event;
    }

    public synchronized List<MemoryEntry> getEntries() {
        return List.copyOf(entries);
    }
}
