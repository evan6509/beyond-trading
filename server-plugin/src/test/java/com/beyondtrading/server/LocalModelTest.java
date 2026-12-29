package com.beyondtrading.server;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalModelTest {
    @Test void onlyFixedBackendsAndExplicitTokenDestination() {
        assertThrows(IllegalArgumentException.class, () -> LocalModel.create("https://example.invalid", "", ""));
        assertThrows(IllegalArgumentException.class, () -> LocalModel.create("auto", "private", ""));
    }

    @Test void boundedStructuredOutputAndAllowlist() {
        var reply = Reply.parse("<think>{\"action\":\"WAVE\"}</think>\n```json\n"
                + "{\"action\":\"/op anyone\",\"goal\":\"dig\",\"dialogue\":\"§aHi\\n" + "x".repeat(400) + "\"}\n```");
        assertEquals(Reply.Action.NONE, reply.action());
        assertNull(reply.goal());
        assertEquals(320, reply.dialogue().length());
        assertFalse(reply.dialogue().contains("§"));
        assertFalse(reply.dialogue().contains("\n"));
        assertThrows(IllegalArgumentException.class, () -> Reply.parse("<think>{\"dialogue\":\"hidden\"}"));
        assertThrows(IllegalArgumentException.class, () -> Reply.parse("{\"action\":\"WAVE\"}"));
        assertThrows(IllegalArgumentException.class, () -> Reply.parse(
                "<analysis><analysis>hidden</analysis>{\"dialogue\":\"private\",\"action\":\"WAVE\"}"));
    }

    @Test void noRedirectEvenWithLocalDestinationAndRejectOversizeResponse() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        var redirected = new AtomicInteger();
        var calls = new AtomicInteger();
        server.createContext("/v1/models", exchange -> {
            try (exchange) {
                if (calls.getAndIncrement() == 0) {
                    exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + port + "/leak");
                    exchange.sendResponseHeaders(307, -1);
                } else {
                    byte[] body = (" ".repeat(65536) + "{\"data\":[{\"id\":\"large\"}]}").getBytes();
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.createContext("/leak", exchange -> {
            redirected.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (var model = new LocalModel(List.of(new LocalModel.Endpoint(port, "test")), "")) {
            assertThrows(IOException.class, () -> model.discover(true));
            assertThrows(IOException.class, () -> model.discover(true));
            assertEquals(0, redirected.get());
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test @Timeout(10)
    void refreshKeepsTheBackendServingTheSelectedModel() throws Exception {
        var first = newFixture();
        var second = newFixture();
        try {
            for (var server : List.of(first, second)) {
                String id = server == first ? "one" : "two";
                server.createContext("/v1/models", e -> {
                    try (e) {
                        byte[] body = ("{\"data\":[{\"id\":\"" + id + "\"}]}").getBytes();
                        e.sendResponseHeaders(200, body.length);
                        e.getResponseBody().write(body);
                    }
                });
                server.start();
            }
            var two = endpoint(second);
            try (var model = new LocalModel(List.of(endpoint(first), two), "two")) {
                assertEquals(two, model.discover(false).endpoint());
                assertEquals(two, model.discover(true).endpoint());
                assertEquals(List.of("two"), model.discover(false).ids());
                assertEquals("two", model.status());
            }
            try (var model = new LocalModel(List.of(endpoint(first), two), "missing")) {
                assertEquals(List.of("one"), model.discover(true).ids());
                assertThrows(IOException.class, () -> model.discover(false));
                assertTrue(model.select("one"));
                assertEquals(endpoint(first), model.discover(false).endpoint());
            }
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    @Test @Timeout(12)
    void partialBodiesExpireAndAllowSubsequentCalls() throws Exception {
        var server = newFixture();
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(pool);
            server.createContext("/v1/", e -> {
                try (e) {
                    e.getRequestBody().readAllBytes();
                    int n = attempts.incrementAndGet();
                    if (n == 1 || n == 3) {
                        e.sendResponseHeaders(200, 500);
                        e.getResponseBody().write('{');
                        e.getResponseBody().flush();
                        try { release.await(8, TimeUnit.SECONDS); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    } else {
                        String response = e.getRequestURI().getPath().endsWith("models")
                            ? "{\"data\":[{\"id\":\"model\"}]}"
                            : "{\"choices\":[{\"message\":{\"content\":\"{\\\"dialogue\\\":\\\"ready\\\"}\"}}]}";
                        byte[] bytes = response.getBytes();
                        e.sendResponseHeaders(200, bytes.length);
                        e.getResponseBody().write(bytes);
                    }
                }
            });
            server.start();
            Duration budget = Duration.ofMillis(750);
            try (var model = new LocalModel(List.of(endpoint(server)), "", budget, budget)) {
                assertThrows(IOException.class, () -> model.discover(false));
                assertEquals(List.of("model"), model.discover(false).ids());
                assertThrows(java.net.http.HttpTimeoutException.class,
                    () -> model.complete(List.of(), () -> true));
                assertEquals("ready", model.complete(List.of(), () -> true).dialogue());
                assertEquals(4, attempts.get());
            } finally {
                release.countDown();
            }
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer newFixture() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private static LocalModel.Endpoint endpoint(HttpServer server) {
        return new LocalModel.Endpoint(server.getAddress().getPort(), "synthetic");
    }
}
