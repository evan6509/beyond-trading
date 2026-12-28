package com.beyondtrading.server;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationsTest {
    private final Plugin plugin = mock(Plugin.class);
    private final Player player = mock(Player.class);
    private final Villager villager = mock(Villager.class);
    private final World world = mock(World.class);
    private final UUID id = UUID.randomUUID();
    private final AtomicReference<String> saved = new AtomicReference<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Thread owner = Thread.currentThread();
    private boolean remote;
    private final CountDownLatch discovering = new CountDownLatch(1);
    private volatile CountDownLatch resume;
    private HttpServer server;
    private Conversations chat;
    private volatile String content = "{\"dialogue\":\"Hello farmer!\",\"action\":\"WAVE\",\"goal\":\"MAKE_FRIENDS\"}";

    @BeforeEach void start() throws Exception {
        when(plugin.isEnabled()).thenReturn(true);
        when(player.isOnline()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("SyntheticName");
        when(player.hasPermission("beyondtrading.use")).thenReturn(true);
        when(player.getWorld()).thenReturn(world);
        when(player.getLocation()).thenReturn(new Location(world, 141, 60, 12345));
        when(villager.getWorld()).thenReturn(world);
        when(villager.isValid()).thenReturn(true);
        when(villager.getUniqueId()).thenReturn(UUID.randomUUID());
        when(villager.getLocation()).thenReturn(new Location(world, 140, 60, 12345));
        var data = mock(PersistentDataContainer.class);
        when(villager.getPersistentDataContainer()).thenReturn(data);
        when(data.get(any(NamespacedKey.class), eq(PersistentDataType.STRING))).thenAnswer(call -> saved.get());
        doAnswer(call -> {
            assertSame(owner, Thread.currentThread());
            saved.set(call.getArgument(2));
            return null;
        }).when(data).set(any(NamespacedKey.class), eq(PersistentDataType.STRING), anyString());

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                String result;
                if (exchange.getRequestURI().getPath().equals("/v1/models")) {
                    discovering.countDown();
                    if (resume != null) {
                        try {
                            resume.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    result = "{\"data\":[{\"id\":\"mock-a\"},{\"id\":\"mock-b\"}]}";
                } else if (exchange.getRequestURI().getPath().equals("/v1/chat/completions")) {
                    requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    result = new Gson().toJson(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
                } else throw new AssertionError("Unexpected request");
                byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var tasks = new Tasks(plugin) {
            @Override boolean owns(Entity entity) {
                assertSame(owner, Thread.currentThread());
                return entity != villager || !remote;
            }
            @Override void enqueue(Player target, Runnable run, Runnable retired) {
                assertNotSame(owner, Thread.currentThread());
                callbacks.add(run);
            }
        };
        chat = new Conversations(tasks, new LocalModel(List.of(
                new LocalModel.Endpoint(server.getAddress().getPort(), "synthetic-key")), ""));
    }

    @AfterEach void stop() {
        if (chat != null) chat.close();
        if (server != null) server.stop(0);
    }

    private void bt(String... args) {
        chat.dispatch(player, "beyondtrading", args);
    }

    private boolean click(EquipmentSlot hand) {
        var event = new PlayerInteractEntityEvent(player, villager, hand);
        chat.interact(event);
        return event.isCancelled();
    }

    private void select() {
        bt("on");
        assertTrue(click(EquipmentSlot.HAND));
    }

    private void complete() throws Exception {
        Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertNotNull(callback);
        callback.run();
    }

    @Test void optingOutDuringDiscoveryPreventsSendingThePrompt() throws Exception {
        select();
        resume = new CountDownLatch(1);
        bt("say", "withdrawn");
        assertTrue(discovering.await(3, TimeUnit.SECONDS));
        bt("off");
        resume.countDown();
        complete();
        assertEquals(1, authorizations.size());
        assertTrue(requests.isEmpty());
        assertFalse(saved.get().contains("withdrawn"));
    }

    @Test void optInTradingAndQuitDoNotContactModel() {
        assertFalse(click(EquipmentSlot.HAND));
        chat.dispatch(player, "ask", new String[]{"secret"});
        bt("say", "secret");
        bt("on");
        when(player.isSneaking()).thenReturn(true);
        assertFalse(click(EquipmentSlot.HAND));
        when(player.isSneaking()).thenReturn(false);
        assertTrue(click(EquipmentSlot.OFF_HAND));
        assertNull(saved.get());
        assertTrue(click(EquipmentSlot.HAND));
        assertNotNull(saved.get());
        bt("say", "x".repeat(401));
        bt("action", "WAVE");
        verify(villager, never()).swingMainHand();
        chat.dispatch(player, "model", new String[]{"refresh"});
        chat.quit(new PlayerQuitEvent(player, null));
        assertFalse(click(EquipmentSlot.HAND));
        bt("decide");
        assertTrue(authorizations.isEmpty());
    }

    @Test void privateMemoryPreservesOtherSpeakersAndMergesConcurrentTurns() throws Exception {
        select();
        UUID other = UUID.randomUUID();
        Journal.load(villager).remember(other, "other-secret", new Reply("private", Reply.Action.NONE, null)).save(villager);
        String name = Journal.load(villager).name();
        bt("say", "first-message");
        bt("say", "duplicate");
        verify(player).sendMessage(contains("Still waiting"));
        Journal.load(villager).remember(other, "late-secret", new Reply("private", Reply.Action.NONE, null)).save(villager);
        complete();
        verify(player).sendMessage("[" + name + "] Hello farmer!");
        verify(villager).swingMainHand();
        assertEquals(1, Journal.load(villager).friend(id).progress());
        assertEquals(2, Journal.load(villager).friend(other).familiarity());
        bt("decide");
        complete();
        assertEquals(2, requests.size());
        assertTrue(requests.getLast().contains("first-message"));
        assertTrue(requests.getLast().contains("Hello farmer!"));
        for (String body : requests) {
            for (String excluded : List.of("duplicate", "12345", "secret", "private", "SyntheticName",
                    id.toString(), other.toString(), villager.getUniqueId().toString(), "synthetic-key"))
                assertFalse(body.contains(excluded), excluded);
        }
        assertEquals(List.of("Bearer synthetic-key", "Bearer synthetic-key", "Bearer synthetic-key"), authorizations);
        bt("forget");
        assertFalse(saved.get().contains("first-message"));
        assertTrue(saved.get().contains("late-secret"));
        assertEquals(name, Journal.load(villager).name());
    }

    @Test void modelSelectionAndStatelessQuestion() throws Exception {
        select();
        when(player.hasPermission("beyondtrading.admin")).thenReturn(true);
        chat.dispatch(player, "model", new String[]{"refresh"});
        complete();
        chat.dispatch(player, "model", new String[]{"mock-b"});
        chat.dispatch(player, "ask", new String[]{"stateless"});
        complete();
        var body = JsonParser.parseString(requests.getFirst()).getAsJsonObject();
        assertEquals("mock-b", body.get("model").getAsString());
        assertEquals(2, body.getAsJsonArray("messages").size());
        verify(player).sendMessage("[Local AI] Hello farmer!");
        verify(villager, never()).swingMainHand();
        assertFalse(saved.get().contains("stateless"));
        bt("action", "DISAGREE");
        verify(villager).shakeHead();
    }

    @Test void movingRegionsAndDistanceRejectLateReplies() throws Exception {
        select();
        bt("say", "message");
        remote = true;
        clearInvocations(villager);
        complete();
        verifyNoInteractions(villager);
        remote = false;
        select();
        bt("say", "second");
        when(player.getLocation()).thenReturn(new Location(world, 180, 60, 12345));
        complete();
        assertEquals(0, Journal.load(villager).friends().size());
        verify(villager, never()).swingMainHand();
    }

    @Test void staleRepliesCannotRestoreForgottenDataOrActAfterLogout() throws Exception {
        for (String operation : List.of("forget", "bye", "off", "reselect", "quit", "disable")) {
            select();
            bt("say", "secret");
            Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
            assertNotNull(callback);
            switch (operation) {
                case "quit" -> chat.quit(new PlayerQuitEvent(player, null));
                case "reselect" -> assertTrue(click(EquipmentSlot.HAND));
                case "disable" -> chat.close();
                default -> bt(operation);
            }
            callback.run();
            assertFalse(saved.get().contains("secret"));
        }
        verify(villager, never()).swingMainHand();
        verify(player, never()).sendMessage(contains("Hello farmer!"));
    }

    @Test void malformedResponseLeavesMemoryUntouchedAndReleasesSlot() throws Exception {
        select();
        content = "bad response";
        bt("decide");
        complete();
        verify(player).sendMessage(contains("No local reply"));
        assertTrue(Journal.load(villager).friends().isEmpty());
        content = "{\"dialogue\":\"OK\"}";
        bt("decide");
        complete();
        assertEquals(1, Journal.load(villager).friends().size());
    }

    @Test void boundedRecentRelationshipsTurnsAndGoalsSurviveSerialization() {
        select();
        var journal = Journal.load(villager);
        var reply = new Reply("answer", Reply.Action.WAVE, Reply.Goal.MAKE_FRIENDS);
        for (int i = 0; i < 10; i++) journal = journal.remember(UUID.randomUUID(), "other", reply);
        for (int i = 0; i < 110; i++) journal = journal.remember(id, "msg" + i, reply);
        journal.save(villager);
        var loaded = Journal.load(villager);
        assertEquals(8, loaded.friends().size());
        assertEquals(100, loaded.friend(id).familiarity());
        assertEquals(5, loaded.friend(id).progress());
        assertEquals(3, loaded.friend(id).turns().size());
        assertEquals("msg107", loaded.friend(id).turns().getFirst().question());
        assertEquals(1, loaded.remember(id, "why?", new Reply("ok", Reply.Action.NONE,
                Reply.Goal.SHARE_KNOWLEDGE)).friend(id).progress());
    }
}
