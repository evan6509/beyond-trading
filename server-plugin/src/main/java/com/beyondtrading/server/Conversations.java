package com.beyondtrading.server;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;

final class Conversations implements Listener, AutoCloseable {
    private static final String USE = "beyondtrading.use";
    private static final String ADMIN = "beyondtrading.admin";
    private static final String HELP = "/bt on | off | say <message> | bye | forget | inspect | decide";
    private static final String FAILED = "No local reply. Check the server's model or try again later.";
    private final Tasks tasks;
    private final LocalModel model;
    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("BeyondTrading-http-", 0).factory());
    private volatile boolean closed;

    // Each selection is a new object. Test identity, even when reselecting the same villager.
    private static final class Session {
        final Player player;
        final Villager villager;
        long touched = System.nanoTime();

        Session(Player player, Villager villager) {
            this.player = player;
            this.villager = villager;
        }
    }

    Conversations(Tasks tasks, LocalModel model) {
        this.tasks = tasks;
        this.model = model;
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        sessions.computeIfPresent(player.getUniqueId(), (id, session) -> session.player == player ? null : session);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void interact(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        if (closed || !(event.getRightClicked() instanceof Villager villager) || !tasks.owns(player)) return;
        Session current = sessions.get(player.getUniqueId());
        if (current == null || current.player != player || player.isSneaking() || !player.hasPermission(USE)
                || !nearby(player, villager)) return;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.HAND) select(player, villager);
    }

    private void select(Player player, Villager villager) {
        var journal = Journal.load(villager);
        sessions.put(player.getUniqueId(), new Session(player, villager));
        player.sendMessage("Talking to " + journal.name() + ". Use /bt say <message> or /bt bye. Sneak-click to trade.");
    }

    private boolean nearby(Player player, Villager villager) {
        // Never inspect a remote villager, even for validity or world. The player is already owned.
        return tasks.owns(villager) && villager.isValid() && !villager.isDead() && !player.isDead()
                && player.getWorld() == villager.getWorld()
                && player.getLocation().distanceSquared(villager.getLocation()) <= 225;
    }

    private boolean active(UUID id, Session session) {
        if (session.villager != null && System.nanoTime() - session.touched < TimeUnit.MINUTES.toNanos(2)
                && nearby(session.player, session.villager)) return true;
        sessions.replace(id, session, new Session(session.player, null));
        session.player.sendMessage("Right-click a nearby villager to start a conversation.");
        return false;
    }

    void dispatch(Player player, String command, String[] args) {
        if (tasks.owns(player)) command(player, command, args);
        else tasks.player(player, () -> command(player, command, args), () -> {});
    }

    private void command(Player player, String command, String[] args) {
        if (closed) return;
        UUID id = player.getUniqueId();
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (command.equals("beyondtrading") && sub.equals("off")) {
            sessions.remove(id);
            player.sendMessage("Beyond Trading off. Existing memories remain.");
            return;
        }
        if (!player.hasPermission(USE) || (command.equals("model") && !player.hasPermission(ADMIN))) {
            player.sendMessage("Permission denied.");
            return;
        }
        if (command.equals("beyondtrading") && sub.equals("on")) {
            sessions.put(id, new Session(player, null));
            player.sendMessage("Enabled until logout. Right-click a villager. /bt say, /bt decide and /ask use a local AI. "
                    + "Villagers save recent turns. Use /bt forget before /bt off.");
            return;
        }
        Session session = sessions.get(id);
        if (session == null || session.player != player) {
            player.sendMessage("Use /bt on to opt in to local AI and saved villager conversations.");
            return;
        }
        if (command.equals("model")) {
            if (args.length == 0) player.sendMessage("Local model: " + model.status());
            else if (sub.equals("refresh")) {
                request(id, session, false, () -> model.discover(true).ids(), ids -> {
                    if (player.hasPermission(ADMIN)) player.sendMessage("Local models: " + String.join(", ", ids));
                });
            } else player.sendMessage(model.select(args[0]) ? "Selected " + model.status()
                    : "Unknown model. Use /model refresh first.");
            return;
        }
        if (command.equals("ask")) {
            String question = String.join(" ", args);
            if (!valid(player, question)) return;
            var messages = List.of(new LocalModel.Message("system",
                    "Answer briefly. Return only a JSON object with a string field called dialogue."),
                    new LocalModel.Message("user", question));
            request(id, session, false,
                    () -> model.complete(messages, () -> !closed && sessions.get(id) == session),
                    reply -> player.sendMessage("[Local AI] " + reply.dialogue()));
            return;
        }
        switch (sub) {
            case "bye" -> {
                sessions.put(id, new Session(player, null));
                player.sendMessage("Conversation closed.");
            }
            case "summon" -> {
                if (!player.hasPermission(ADMIN)) {
                    player.sendMessage("Permission denied.");
                    return;
                }
                var villager = player.getWorld().spawn(player.getLocation(), Villager.class);
                if (nearby(player, villager)) select(player, villager);
            }
            case "say", "decide", "inspect", "forget", "action" -> {
                if (!active(id, session)) return;
                session.touched = System.nanoTime();
                villagerCommand(id, session, sub, args);
            }
            default -> player.sendMessage(HELP);
        }
    }

    private static boolean valid(Player player, String question) {
        if (!question.isBlank() && question.length() <= 400) return true;
        player.sendMessage("Use a message of 1 to 400 characters.");
        return false;
    }

    private void villagerCommand(UUID id, Session session, String sub, String[] args) {
        Player player = session.player;
        Villager villager = session.villager;
        Journal journal = Journal.load(villager);
        switch (sub) {
            case "forget" -> {
                sessions.put(id, new Session(player, villager));
                journal.forget(id).save(villager);
                player.sendMessage(journal.name() + " forgot your conversations.");
            }
            case "action" -> {
                if (!player.hasPermission(ADMIN)) {
                    player.sendMessage("Permission denied.");
                    return;
                }
                var action = args.length == 2 ? Reply.choice(Reply.Action.class, args[1], null) : null;
                if (action == null) player.sendMessage("Choose FACE_PLAYER, SOCIALIZE, WAVE, DISAGREE or NONE.");
                else {
                    action.perform(villager, player);
                    player.sendMessage(journal.name() + " chose " + action + ".");
                }
            }
            case "inspect" -> {
                var friend = journal.friend(id);
                player.sendMessage(journal.name() + " (" + journal.traits() + ") • familiarity "
                        + friend.familiarity() + "/100 • " + friend.goal() + " " + friend.progress()
                        + "/5 • saved turns " + friend.turns().size());
            }
            case "say", "decide" -> {
                String question = sub.equals("decide") ? "" : String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (sub.equals("say") && !valid(player, question)) return;
                var job = villager.getProfession();
                String profession = job == null ? "unemployed" : job.getKey().getKey();
                var messages = journal.prompt(id, profession, question);
                request(id, session, true,
                        () -> model.complete(messages, () -> !closed && sessions.get(id) == session), reply -> {
                    // Merge against fresh state. A second player may have spoken during HTTP.
                    Journal latest = Journal.load(villager);
                    latest.remember(id, question, reply).save(villager);
                    reply.action().perform(villager, player);
                    player.sendMessage("[" + latest.name() + "] " + reply.dialogue());
                });
            }
        }
    }

    private <T> void request(UUID id, Session session, boolean needsVillager, Callable<T> work, Consumer<T> deliver) {
        Player player = session.player;
        if (!busy.add(id)) {
            player.sendMessage("Still waiting for your last request.");
            return;
        }
        try {
            workers.execute(() -> {
                T result;
                try {
                    if (closed || sessions.get(id) != session) {
                        busy.remove(id);
                        return;
                    }
                    result = work.call();
                } catch (Exception unavailable) {
                    result = null; // Never log a prompt, response, key or transport exception.
                }
                T answer = result;
                tasks.player(player, () -> {
                    busy.remove(id);
                    if (closed || sessions.get(id) != session || !player.hasPermission(USE) || player.isDead()) return;
                    if (needsVillager && !active(id, session)) return;
                    if (answer == null) player.sendMessage(FAILED);
                    else deliver.accept(answer);
                }, () -> {
                    busy.remove(id);
                    sessions.remove(id, session);
                });
            });
        } catch (RejectedExecutionException busyServer) {
            busy.remove(id);
            player.sendMessage("The local model is busy. Try again later.");
        }
    }

    @Override
    public void close() {
        closed = true;
        sessions.clear();
        busy.clear();
        workers.shutdownNow();
        model.close();
    }
}
