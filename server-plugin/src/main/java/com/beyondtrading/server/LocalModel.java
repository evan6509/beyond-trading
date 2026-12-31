package com.beyondtrading.server;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.net.http.HttpTimeoutException;

/** OpenAI-compatible transport. Only workers call discovery or completion. */
final class LocalModel implements AutoCloseable {
    record Message(String role, String content) {}
    record Endpoint(int port, String token) {}
    record Catalog(Endpoint endpoint, List<String> ids) {}
    private static final Gson GSON = new Gson();
    private final List<Endpoint> endpoints;
    private final HttpClient http;
    private final Duration discoveryTimeout;
    private final Duration completionTimeout;
    private final Object discoveryLock = new Object();
    private volatile Catalog catalog;
    private volatile String selected;

    static LocalModel create(String backend, String token, String model) {
        var studio = new Endpoint(1234, token.isEmpty() ? "lm-studio" : token);
        var vllm = new Endpoint(8000, token.isEmpty() ? "token-abc123" : token);
        List<Endpoint> endpoints = switch (backend) {
            case "lm-studio" -> List.of(studio);
            case "vllm" -> List.of(vllm);
            case "auto" -> {
                if (!token.isEmpty()) throw new IllegalArgumentException("Pin backend before setting api-key");
                yield List.of(studio, vllm);
            }
            default -> throw new IllegalArgumentException("Unknown local backend");
        };
        return new LocalModel(endpoints, model);
    }

    LocalModel(List<Endpoint> endpoints, String selected) {
        this(endpoints, selected, Duration.ofSeconds(3), Duration.ofSeconds(30));
    }

    LocalModel(List<Endpoint> endpoints, String selected, Duration discoveryTimeout, Duration completionTimeout) {
        this.discoveryTimeout = discoveryTimeout;
        this.completionTimeout = completionTimeout;
        this.endpoints = List.copyOf(endpoints);
        this.selected = selected;
        http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    private JsonObject request(Endpoint endpoint, String body) throws IOException, InterruptedException {
        String path = body == null ? "models" : "chat/completions";
        Duration timeout = body == null ? discoveryTimeout : completionTimeout;
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + endpoint.port + "/v1/" + path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + endpoint.token);
        if (body != null) builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        var pending = http.sendAsync(builder.build(),
                BodyHandlers.limiting(BodyHandlers.ofString(StandardCharsets.UTF_8), 65536));
        // Java 25 cancels the request timer at headers. Bound the body read too.
        try {
            var response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) throw new IOException("Local request failed");
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (TimeoutException timeoutError) {
            throw new HttpTimeoutException("Local response timed out");
        } catch (ExecutionException error) {
            throw new IOException("Local request failed", error.getCause());
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    Catalog discover(boolean refresh) throws IOException, InterruptedException {
        synchronized (discoveryLock) {
            var cached = catalog;
            if (!refresh && cached != null && (selected.isEmpty() || cached.ids.contains(selected))) return cached;
            return probe(refresh);
        }
    }

    private Catalog probe(boolean refresh) throws IOException, InterruptedException {
        Catalog available = null;
        for (Endpoint endpoint : endpoints) {
            try {
                var ids = new ArrayList<String>();
                for (var element : request(endpoint, null).getAsJsonArray("data")) {
                    String id = element.getAsJsonObject().get("id").getAsString();
                    if (id.matches("[a-zA-Z0-9._:/+@-]{1,160}")) ids.add(id);
                    if (ids.size() == 64) break;
                }
                if (ids.isEmpty()) continue;
                var candidate = new Catalog(endpoint, List.copyOf(ids));
                if (available == null) available = candidate;
                synchronized (this) {
                    if (selected.isEmpty() || ids.contains(selected)) {
                        catalog = candidate;
                        return candidate;
                    }
                }
            } catch (IOException | RuntimeException unavailable) {
                // Probe only the configured loopback candidates. Never forward a failed POST.
            }
        }
        // If the selected model really disappeared, still let an admin pick a replacement.
        synchronized (this) {
            if (refresh && available != null) {
                catalog = available;
                return available;
            }
            // A failed completion must not invalidate the list an administrator just
            // received from /model refresh. Only an explicit refresh replaces that list.
            if (refresh) catalog = null;
            throw new IOException("No matching local model");
        }
    }

    String status() {
        var current = catalog;
        if (!selected.isEmpty()) return selected;
        return current == null ? "automatic (not discovered yet)" : current.ids.getFirst();
    }

    synchronized boolean select(String id) {
        var current = catalog;
        if (current == null || !current.ids.contains(id)) return false;
        selected = id;
        return true;
    }

    Reply complete(List<Message> messages, BooleanSupplier stillActive) throws IOException, InterruptedException {
        Catalog current = discover(false);
        String id = selected;
        if (id.isEmpty()) id = current.ids.getFirst();
        if (!current.ids.contains(id)) throw new IOException("Model unavailable");
        String body = GSON.toJson(Map.of("model", id, "messages", messages, "max_tokens", 512,
                "temperature", 0.6, "stream", false));
        // Discovery can take seconds. Drop a withdrawn request before posting the prompt.
        if (!stillActive.getAsBoolean()) throw new IOException("Conversation closed");
        var result = request(current.endpoint, body);
        return Reply.parse(result.getAsJsonArray("choices").get(0).getAsJsonObject()
                .getAsJsonObject("message").get("content").getAsString());
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
