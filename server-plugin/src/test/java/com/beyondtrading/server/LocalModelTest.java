package com.beyondtrading.server;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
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
}
