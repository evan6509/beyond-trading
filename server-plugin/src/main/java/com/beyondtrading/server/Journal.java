package com.beyondtrading.server;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Villager;
import org.bukkit.persistence.PersistentDataType;

/** Stored with the vanilla villager. Read and update only while owning the villager. */
record Journal(String name, String traits, List<Friend> friends) {
    private static final NamespacedKey KEY = new NamespacedKey("beyondtrading", "journal_v1");
    private static final String DECIDE = "Decide what to do next and explain it briefly.";
    private static final Gson GSON = new Gson();
    private static final String[] NAMES = {"Thomas", "Ada", "Bram", "Fern", "Mira", "Linden", "Pip", "Rowan"};
    private static final String[] TRAITS = {"friendly and cautious", "curious and lively",
            "quiet and observant", "practical and patient"};

    record Turn(String question, String answer) {}
    record Friend(UUID id, int familiarity, Reply.Goal goal, int progress, List<Turn> turns) {}

    static Journal load(Villager villager) {
        var data = villager.getPersistentDataContainer();
        String saved = data.get(KEY, PersistentDataType.STRING);
        if (saved != null) return GSON.fromJson(saved, Journal.class);
        int seed = villager.getUniqueId().hashCode();
        var fresh = new Journal(NAMES[seed & 7], TRAITS[(seed >>> 3) & 3], List.of());
        fresh.save(villager);
        return fresh;
    }

    void save(Villager villager) {
        villager.getPersistentDataContainer().set(KEY, PersistentDataType.STRING, GSON.toJson(this));
    }

    Friend friend(UUID id) {
        return friends.stream().filter(f -> f.id.equals(id)).findFirst()
                .orElseGet(() -> new Friend(id, 0, Reply.Goal.MAKE_FRIENDS, 0, List.of()));
    }

    Journal forget(UUID id) {
        return new Journal(name, traits, friends.stream().filter(f -> !f.id.equals(id)).toList());
    }

    Journal remember(UUID id, String question, Reply reply) {
        Friend old = friend(id);
        var turns = new ArrayList<>(old.turns);
        turns.add(new Turn(Reply.clean(question, 140), Reply.clean(reply.dialogue(), 140)));
        if (turns.size() > 3) turns.removeFirst();
        var goal = reply.goal() == null ? old.goal : reply.goal();
        boolean progressed = switch (goal) {
            case MAKE_FRIENDS -> reply.action() == Reply.Action.SOCIALIZE || reply.action() == Reply.Action.WAVE;
            case SHARE_KNOWLEDGE -> question.contains("?");
            case LEARN_NEWS -> !question.isBlank() && !question.contains("?");
        };
        int progress = (goal == old.goal ? old.progress : 0) + (progressed ? 1 : 0);
        var recent = new ArrayList<>(forget(id).friends);
        recent.addFirst(new Friend(id, Math.min(100, old.familiarity + 1), goal, Math.min(5, progress), turns));
        if (recent.size() > 8) recent.removeLast();
        return new Journal(name, traits, recent);
    }

    // Only this speaker's turns leave the journal. No player identifiers or custom entity names.
    List<LocalModel.Message> prompt(UUID id, String profession, String question) {
        Friend friend = friend(id);
        var messages = new ArrayList<LocalModel.Message>();
        messages.add(new LocalModel.Message("system", "You are " + name + ", a " + traits + " Minecraft "
                + profession + " villager. Familiarity " + friend.familiarity + "/100. Goal " + friend.goal
                + " (" + friend.progress + "/5). Choose a new goal when complete. "
                + "Answer briefly in character. Return only JSON with string fields dialogue, action "
                + "(NONE, FACE_PLAYER, SOCIALIZE, DISAGREE, WAVE) and goal (MAKE_FRIENDS, SHARE_KNOWLEDGE, LEARN_NEWS)."));
        for (var turn : friend.turns) {
            messages.add(new LocalModel.Message("user", turn.question.isEmpty() ? DECIDE : turn.question));
            messages.add(new LocalModel.Message("assistant", GSON.toJson(Map.of("dialogue", turn.answer))));
        }
        messages.add(new LocalModel.Message("user", question.isEmpty() ? DECIDE : question));
        return List.copyOf(messages);
    }
}
