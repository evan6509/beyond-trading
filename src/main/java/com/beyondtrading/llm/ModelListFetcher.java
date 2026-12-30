package com.beyondtrading.llm;

import com.beyondtrading.BeyondTradingMod;
import com.beyondtrading.config.LLMConfig;
import com.beyondtrading.llm.LLMTransport.Endpoint;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class ModelListFetcher {
    private static final int PROBE_TIMEOUT_MS = 5_000;
    private static final int MAX_CATALOG_BYTES = 1_048_576;
    private static final List<Endpoint> FALLBACKS = List.of(
        new Endpoint("http://localhost:1234/v1", "lm-studio"),
        new Endpoint("http://localhost:8000/v1", "token-abc123")
    );

    /** A completion must take its URL, bearer token and model choices from one publication. */
    record Catalog(Endpoint configured, String preferred, Endpoint detected, List<String> models) {
        static Catalog empty(Endpoint configured) {
            return new Catalog(configured, null, null, List.of());
        }

        Endpoint endpoint() {
            return detected == null ? configured : detected;
        }
    }

    private final LLMTransport transport;
    private final LongSupplier probeClock;
    private volatile Catalog catalog = Catalog.empty(null);
    private Endpoint probing;
    private String probingModel;
    private CompletableFuture<Catalog> pending;
    private CompletableFuture<Void> refresh;
    private long lastProbe;

    ModelListFetcher(LLMTransport transport, LongSupplier probeClock) {
        this.transport = transport;
        this.probeClock = probeClock;
    }

    Catalog snapshot(LLMConfig config) {
        Endpoint configured = Endpoint.configured(config);
        Catalog current = catalog;
        return configured.equals(current.configured()) && java.util.Objects.equals(config.model(), current.preferred())
            ? current : Catalog.empty(configured);
    }

    private static Catalog current() {
        var transport = LLMTransport.current();
        return transport == null ? Catalog.empty(null) : transport.models.snapshot(transport.config.get());
    }

    public static List<String> getCachedModels() {
        return current().models();
    }

    public static String getWorkingBaseUrl() {
        Endpoint detected = current().detected();
        return detected == null ? null : detected.baseUrl();
    }

    public static String getWorkingApiKey() {
        Endpoint detected = current().detected();
        return detected == null ? null : detected.apiKey();
    }

    public static void refreshInBackground() {
        var transport = LLMTransport.current();
        if (transport != null) transport.models.request(true);
    }

    public static CompletableFuture<Void> refreshAsync() {
        var transport = LLMTransport.current();
        return transport == null ? CompletableFuture.completedFuture(null) : transport.models.request(false);
    }

    public static void refresh() {
        refreshAsync().join();
    }

    /** Recovery belongs to the server that issued the failed call, even across restarts. */
    void recover(Catalog failed) {
        if (failed.equals(snapshot(transport.config.get()))) request(true);
    }

    private synchronized CompletableFuture<Void> request(boolean background) {
        var config = transport.config.get();
        Endpoint configured = Endpoint.configured(config);
        long now = probeClock.getAsLong();
        if (configured.equals(probing) && java.util.Objects.equals(config.model(), probingModel)) {
            if (!refresh.isDone()) return refresh;
            if (background && now - lastProbe < TimeUnit.SECONDS.toNanos(15)) {
                return CompletableFuture.completedFuture(null);
            }
        } else if (refresh != null) {
            refresh.cancel(true);
        }
        probing = configured;
        probingModel = config.model();
        lastProbe = now;
        List<Endpoint> candidates = new ArrayList<>();
        candidates.add(configured);
        for (var endpoint : FALLBACKS) {
            if (!endpoint.baseUrl().equals(configured.baseUrl())) candidates.add(endpoint);
        }
        int timeout = Math.min(config.timeoutMs(), candidates.size() * PROBE_TIMEOUT_MS);
        // Reserve enough of the overall deadline to publish an earlier usable
        // catalog even if another candidate stalls after returning headers.
        int perEndpoint = Math.max(1, timeout / (candidates.size() + 1));
        var work = transport.probe(timeout, Catalog.empty(configured),
            call -> discover(call, configured, config.model(), candidates, perEndpoint));
        pending = work;
        refresh = work.thenAccept(next -> publish(work, next));
        refresh.whenComplete((ignored, error) -> {
            if (error != null) work.cancel(true);
        });
        return refresh;
    }

    private synchronized void publish(CompletableFuture<Catalog> work, Catalog next) {
        var current = transport.config.get();
        if (pending != work || !next.configured().equals(Endpoint.configured(current))
            || !java.util.Objects.equals(probingModel, current.model())) return;
        catalog = next;
        if (next.detected() == null) {
            BeyondTradingMod.LOGGER.warn("No local LLM endpoint with available models found");
        } else {
            BeyondTradingMod.LOGGER.info("Connected to {} — {} model(s) available",
                next.detected().baseUrl(), next.models().size());
        }
    }

    private Catalog discover(LLMTransport.Call call, Endpoint configured, String preferred,
            List<Endpoint> candidates, int perEndpoint) throws InterruptedException {
        Catalog fallback = Catalog.empty(configured);
        for (var endpoint : candidates) {
            try {
                var response = call.send(endpoint.request("/models").GET(), MAX_CATALOG_BYTES, perEndpoint);
                if (response.statusCode() != 200) continue;
                var data = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("data");
                if (data == null) continue;
                var models = new TreeSet<String>();
                for (var item : data) {
                    if (!item.isJsonObject()) continue;
                    var id = item.getAsJsonObject().get("id");
                    if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()
                        && !id.getAsString().isBlank()) models.add(id.getAsString());
                }
                if (models.isEmpty()) continue;
                var candidate = new Catalog(configured, preferred, endpoint, List.copyOf(models));
                if (preferred == null || preferred.isBlank() || models.contains(preferred)) return candidate;
                if (fallback.detected() == null) fallback = candidate;
            } catch (IOException | RuntimeException e) {
                BeyondTradingMod.LOGGER.debug("Local model probe failed", e);
            }
        }
        return fallback;
    }
}
