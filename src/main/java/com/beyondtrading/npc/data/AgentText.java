package com.beyondtrading.npc.data;

/** Keep stored text on one line and within a UTF-16 budget without splitting a surrogate pair. */
public final class AgentText {
    private AgentText() {}

    public static String compact(String text, int limit) {
        if (text == null || limit <= 0) return "";
        String line = text.replaceAll("(?U)[\\s\\p{Cs}]+", " ").strip();
        if (line.length() <= limit) return line;
        int end = limit - 1;
        if (end > 0 && Character.isHighSurrogate(line.charAt(end - 1))) end--;
        return line.substring(0, end).stripTrailing() + "…";
    }
}
