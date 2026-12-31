package com.beyondtrading.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Locale;
import java.util.regex.Pattern;
import org.bukkit.EntityEffect;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;

/** A small subset of the Fabric structured reply protocol. No free-form goals or commands. */
record Reply(String dialogue, Action action, Goal goal) {
    private static final Pattern REASONING_TAG = Pattern.compile("(?i)<\\s*(/?)\\s*(think|analysis)\\b(\\s*>)?");

    enum Goal { MAKE_FRIENDS, SHARE_KNOWLEDGE, LEARN_NEWS }

    enum Action {
        NONE, FACE_PLAYER, SOCIALIZE, DISAGREE, WAVE;

        void perform(Villager villager, Player player) {
            if (villager.isSleeping()) return;
            switch (this) {
                case FACE_PLAYER -> {
                    var eye = villager.getEyeLocation();
                    var vector = player.getEyeLocation().toVector().subtract(eye.toVector());
                    if (vector.lengthSquared() > 0.001) {
                        eye.setDirection(vector);
                        villager.setRotation(eye.getYaw(), eye.getPitch());
                    }
                }
                case SOCIALIZE -> villager.playEffect(EntityEffect.VILLAGER_HAPPY);
                case DISAGREE -> villager.shakeHead();
                case WAVE -> villager.swingMainHand();
                case NONE -> {}
            }
        }
    }

    static String clean(String text, int limit) {
        String compact = text.replaceAll("[\\p{Cc}\\p{Cf}§]", " ").replaceAll("\\s+", " ").strip();
        return compact.substring(0, Math.min(limit, compact.length()));
    }

    private static String field(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    static <E extends Enum<E>> E choice(Class<E> type, String raw, E fallback) {
        try {
            return Enum.valueOf(type, raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    static Reply parse(String content) {
        // Only the final object may drive behavior. Reject unfinished reasoning and prose.
        String text = content.strip();
        var tags = REASONING_TAG.matcher(text);
        if (tags.find()) {
            String name = tags.group(2);
            if (tags.start() != 0 || !tags.group(1).isEmpty() || tags.group(3) == null
                    || !tags.find() || tags.group(1).isEmpty() || tags.group(3) == null
                    || !tags.group(2).equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("Malformed reasoning");
            }
            text = text.substring(tags.end()).strip();
            if (tags.find()) throw new IllegalArgumentException("Unexpected reasoning");
        }
        if (text.startsWith("```") && text.endsWith("```") && text.contains("\n")) {
            text = text.substring(text.indexOf('\n') + 1, text.length() - 3).strip();
        }
        if (!text.startsWith("{")) throw new IllegalArgumentException("Expected structured dialogue");
        var json = JsonParser.parseString(text).getAsJsonObject();
        String dialogue = clean(field(json, "dialogue"), 320);
        if (dialogue.isBlank()) throw new IllegalArgumentException("Empty dialogue");
        return new Reply(dialogue, choice(Action.class, field(json, "action"), Action.NONE),
                choice(Goal.class, field(json, "goal"), null));
    }
}
