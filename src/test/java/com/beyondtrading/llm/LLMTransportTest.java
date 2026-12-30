package com.beyondtrading.llm;

import com.beyondtrading.config.LLMConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** No sockets. Each mock exchange stays pending until the test supplies a response. */
class LLMTransportTest {
    private static final List<Map<String, String>> INPUT = List.of(Map.of("role", "user", "content", "Hi"));
    private static final String BASE = "http://127.0.0.1:9876/v1";
    private static final String ANSWER = """
        {"choices":[{"message":{"content":"hello"}}]}
        """;
    private static final String MODELS = """
        {"data":[{"id":"z"},{"id":"a"},{"id":"a"}]}
        """;
    private static final String NO_MODELS = "{\"data\":[]}";

    private final HttpClient client = mock(HttpClient.class);
    private final BlockingQueue<Exchange> requests = new LinkedBlockingQueue<>();
    private final AtomicLong probeNanos = new AtomicLong();
    private final LLMInterface llm = new LLMInterface();
    private volatile LLMConfig config = new LLMConfig(BASE, "configured", "missing", 10_000, "on");

    @BeforeEach
    void setup() {
        // Class initialization and the Minecraft logger are outside the simulated request budget.
        assertNotNull(com.beyondtrading.BeyondTradingMod.LOGGER);
        LLMInterface.beginShutdown();
        when(client.<String>sendAsync(any(), any())).thenAnswer(invocation -> {
            Exchange exchange = new Exchange(invocation.getArgument(0), invocation.getArgument(1),
                new CompletableFuture<>());
            requests.add(exchange);
            return exchange.pending();
        });
        LLMTransport.start(client, () -> config, probeNanos::get);
    }

    @AfterEach
    void shutdown() {
        LLMInterface.beginShutdown();
    }

    @Test
    void cancellationReclaimsAutonomousCapacityAndReservesPlayerAccess() throws Exception {
        var npc = llm.chatAsync(INPUT, false);
        Exchange first = take();
        assertEquals(Optional.empty(), new LLMInterface().chatAsync(INPUT, false).get(1, TimeUnit.SECONDS));
        var player = new LLMInterface().askAsync(INPUT);
        Exchange second = take();
        assertTrue(npc.cancel(true));
        first.assertCancelled();
        var replacement = llm.chatAsync(INPUT, false);
        Exchange third = take();
        second.reply(200, ANSWER);
        assertEquals(Optional.of("hello"), player.get(2, TimeUnit.SECONDS));
        assertTrue(replacement.cancel(true));
        third.assertCancelled();
        assertTrue(requests.isEmpty());
    }

    @Test
    void fullQueueRejectsImmediatelyAndQueuedCancellationReclaimsSpace() throws Exception {
        var first = llm.askAsync(INPUT);
        Exchange busy = take();
        llm.askAsync(INPUT);
        take();
        var queued = llm.chatAsync(INPUT, true);
        for (int i = 0; i < 7; i++) assertFalse(llm.askAsync(INPUT).isDone());
        assertEquals(Optional.empty(), llm.askAsync(INPUT).get(1, TimeUnit.SECONDS));
        assertTrue(queued.cancel(true));
        assertFalse(llm.askAsync(INPUT).isDone());
        assertTrue(first.cancel(true));
        busy.assertCancelled();
        assertFalse(take().json().has("response_format"), "Cancelled queued job must not send");
    }

    @Test
    void deadlineIncludesTimeInQueueAndStalledBodyAcrossRetries() throws Exception {
        // Both workers are busy with long-timeout operations.
        var first = llm.askAsync(INPUT);
        take();
        llm.askAsync(INPUT);
        take();
        config = new LLMConfig(BASE, "configured", "missing", 1_000, "on");
        assertEquals(Optional.empty(), llm.askAsync(INPUT).get(3, TimeUnit.SECONDS));
        assertTrue(requests.isEmpty());
        first.cancel(true);
        var request = llm.chatAsync(INPUT, true);
        Exchange attempt = take();
        attempt.reply(400, "unsupported reasoning_effort");
        Exchange retry = take();
        assertTrue(retry.request().timeout().orElseThrow().compareTo(attempt.request().timeout().orElseThrow()) < 0);
        // A response that produced headers but never completes the body.
        var body = retry.handler().apply(mock(HttpResponse.ResponseInfo.class));
        body.onSubscribe(mock(Flow.Subscription.class));
        body.onNext(List.of(ByteBuffer.wrap(new byte[] {'{'})));
        assertFalse(body.getBody().toCompletableFuture().isDone());
        assertEquals(Optional.empty(), request.get(3, TimeUnit.SECONDS));
        retry.assertCancelled();
        assertTrue(requests.isEmpty());
    }

    @Test
    void failuresDoNotFanOutIntoCompatibilityRetries() throws Exception {
        for (int code : List.of(500, 429, 401, 400, 200)) {
            var request = llm.chatAsync(INPUT, true);
            take().reply(code, code == 500 ? "unsupported reasoning_effort" : "{}");
            assertEquals(Optional.empty(), request.get(2, TimeUnit.SECONDS));
            assertTrue(requests.isEmpty());
        }
        var failure = llm.chatAsync(INPUT, true);
        take().pending().completeExceptionally(new IOException("body interrupted"));
        assertEquals(Optional.empty(), failure.get(2, TimeUnit.SECONDS));
        assertTrue(requests.isEmpty());
    }

    @Test
    void rejectedOptionsAndContextAreAdjustedWithoutBringingOldOptionsBack() throws Exception {
        var request = llm.chatAsync(List.of(Map.of("role", "system", "content", "x".repeat(12_000))), true);
        Exchange on = take();
        assertEquals("on", on.json().get("reasoning_effort").getAsString());
        on.reply(422, "reasoning_effort invalid");
        Exchange low = take();
        assertEquals("low", low.json().get("reasoning_effort").getAsString());
        low.reply(400, "unsupported reasoning_effort");
        Exchange noReasoning = take();
        assertFalse(noReasoning.json().has("reasoning_effort"));
        noReasoning.reply(400, "unsupported response_format");
        Exchange noFormat = take();
        assertFalse(noFormat.json().has("response_format"));
        noFormat.reply(400, "maximum context length exceeded");
        Exchange compact = take();
        var payload = compact.json();
        assertFalse(payload.has("reasoning_effort"));
        assertFalse(payload.has("response_format"));
        assertTrue(payload.get("max_tokens").getAsInt() < noFormat.json().get("max_tokens").getAsInt());
        assertTrue(payload.getAsJsonArray("messages").get(0).getAsJsonObject()
            .get("content").getAsString().length() <= 8_000);
        compact.reply(200, """
            {"choices":[{"message":{"content":"{\\"action\\":\\"GO_HOME\\"}"}}]}
            """);
        assertEquals("GO_HOME", request.get(2, TimeUnit.SECONDS).orElseThrow().action());
        assertTrue(requests.isEmpty());
    }

    @Test
    void emptyThinkingAnswerCanRetryOnceWithReasoningDisabled() throws Exception {
        var request = llm.askAsync(INPUT);
        take().reply(200, """
            {"choices":[{"message":{"content":"","reasoning_content":"..."}}]}
            """);
        Exchange retry = take();
        assertEquals("none", retry.json().get("reasoning_effort").getAsString());
        retry.reply(200, ANSWER);
        assertEquals(Optional.of("hello"), request.get(2, TimeUnit.SECONDS));
    }

    @Test
    void discoversNonemptyCatalogAndUsesItsOwnKeyAndModelTogether() throws Exception {
        var discovery = ModelListFetcher.refreshAsync();
        assertSame(discovery, ModelListFetcher.refreshAsync());
        Exchange configured = take();
        assertEquals("Bearer configured", configured.authorization());
        configured.reply(200, """
            {"data":[{},{"id":""},{"id":null}]}
            """);
        Exchange fallback = take();
        assertEquals(1234, fallback.request().uri().getPort());
        assertEquals("Bearer lm-studio", fallback.authorization());
        fallback.reply(200, MODELS);
        take().reply(200, NO_MODELS);
        discovery.get(2, TimeUnit.SECONDS);
        assertEquals(List.of("a", "z"), ModelListFetcher.getCachedModels());

        var request = llm.askAsync(INPUT);
        Exchange completion = take();
        assertEquals(1234, completion.request().uri().getPort());
        assertEquals("Bearer lm-studio", completion.authorization());
        assertEquals("a", completion.json().get("model").getAsString());
        completion.reply(200, ANSWER);
        assertTrue(request.get(2, TimeUnit.SECONDS).isPresent());

        config = new LLMConfig(BASE, "changed", "selected", 10_000);
        assertTrue(ModelListFetcher.getCachedModels().isEmpty());
        assertNull(ModelListFetcher.getWorkingBaseUrl());
        llm.askAsync(INPUT);
        Exchange changed = take();
        assertEquals(9876, changed.request().uri().getPort());
        assertEquals("Bearer changed", changed.authorization());
        assertEquals("selected", changed.json().get("model").getAsString());
    }

    @Test
    void selectedModelWinsOverAnEarlierDisjointCatalog() throws Exception {
        config = new LLMConfig(BASE, "configured", "selected", 10_000);
        var discovery = ModelListFetcher.refreshAsync();
        take().reply(200, MODELS);
        take().reply(200, "{\"data\":[{\"id\":\"selected\"}]}");
        discovery.get(2, TimeUnit.SECONDS);
        assertEquals(List.of("selected"), ModelListFetcher.getCachedModels());
        var result = llm.askAsync(INPUT);
        var completion = take();
        assertEquals(1234, completion.request().uri().getPort());
        assertEquals("selected", completion.json().get("model").getAsString());
        completion.reply(200, ANSWER);
        assertTrue(result.get(2, TimeUnit.SECONDS).isPresent());
    }

    @Test
    void selectingAnotherModelImmediatelyInvalidatesTheOldCatalog() throws Exception {
        config = new LLMConfig(BASE, "configured", "a", 10_000);
        var initial = ModelListFetcher.refreshAsync();
        take().reply(200, MODELS);
        initial.get(2, TimeUnit.SECONDS);
        config = new LLMConfig(BASE, "configured", "new", 10_000);
        var discovery = ModelListFetcher.refreshAsync();
        var pending = take();
        assertTrue(ModelListFetcher.getCachedModels().isEmpty());
        var chat = llm.askAsync(INPUT);
        var request = take();
        assertEquals("new", request.json().get("model").getAsString());
        request.reply(200, ANSWER);
        assertTrue(chat.get(2, TimeUnit.SECONDS).isPresent());
        pending.reply(200, "{\"data\":[{\"id\":\"new\"}]}");
        discovery.get(2, TimeUnit.SECONDS);
        assertEquals(List.of("new"), ModelListFetcher.getCachedModels());
    }

    @Test
    void emptyDiscoveryClearsThePreviousDetection() throws Exception {
        config = new LLMConfig(BASE, "configured", "a", 10_000);
        var initial = ModelListFetcher.refreshAsync();
        take().reply(200, MODELS);
        initial.get(2, TimeUnit.SECONDS);
        assertEquals(BASE, ModelListFetcher.getWorkingBaseUrl());
        var empty = ModelListFetcher.refreshAsync();
        replyToProbes(NO_MODELS);
        empty.get(2, TimeUnit.SECONDS);
        assertNull(ModelListFetcher.getWorkingBaseUrl());
        assertNull(ModelListFetcher.getWorkingApiKey());
        assertTrue(ModelListFetcher.getCachedModels().isEmpty());
    }

    @Test
    void modelNotFoundAfterEmptyStartupDiscoversLateModelForNextCompletion() throws Exception {
        startWithEmptyCatalog();
        probeNanos.set(TimeUnit.SECONDS.toNanos(15));
        var missing = llm.askAsync(INPUT);
        Exchange completion = take();
        assertEquals("missing", completion.json().get("model").getAsString());
        completion.reply(404, "model not found");
        assertTrue(missing.get(2, TimeUnit.SECONDS).isEmpty());

        replyToProbes(MODELS);
        awaitDiscoveryIdle();
        assertEquals(List.of("a", "z"), ModelListFetcher.getCachedModels());
        assertTrue(requests.isEmpty(), "The failed completion must not be replayed");

        var next = llm.askAsync(INPUT);
        Exchange recovered = take();
        assertEquals(BASE + "/chat/completions", recovered.request().uri().toString());
        assertEquals("a", recovered.json().get("model").getAsString());
        recovered.reply(200, ANSWER);
        assertEquals(Optional.of("hello"), next.get(2, TimeUnit.SECONDS));
    }

    @Test
    void repeatedModelNotFoundResponsesRespectTheDiscoveryCooldown() throws Exception {
        startWithEmptyCatalog();
        for (int second : List.of(14, 15, 29)) {
            probeNanos.set(TimeUnit.SECONDS.toNanos(second));
            var missing = llm.chatAsync(INPUT, true);
            take().reply(404, "model not found");
            assertTrue(missing.get(2, TimeUnit.SECONDS).isEmpty());
            if (second == 15) replyToProbes(NO_MODELS);
            awaitDiscoveryIdle();
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    void supersededProbeAndOldServerCannotPublishAStaleCatalog() throws Exception {
        var obsolete = ModelListFetcher.refreshAsync();
        Exchange old = take();
        config = new LLMConfig(BASE, "rotated", "a", 10_000);
        var next = ModelListFetcher.refreshAsync();
        old.assertCancelled();
        assertTrue(obsolete.isCancelled());
        Exchange current = take();
        assertEquals("Bearer rotated", current.authorization());
        current.reply(200, MODELS);
        next.get(2, TimeUnit.SECONDS);
        assertEquals("rotated", ModelListFetcher.getWorkingApiKey());

        var probe = ModelListFetcher.refreshAsync();
        Exchange pendingProbe = take();
        var chat = llm.askAsync(INPUT);
        Exchange pendingChat = take();
        LLMInterface.beginShutdown();
        verify(client).shutdownNow();
        pendingChat.assertCancelled();
        pendingProbe.assertCancelled();
        assertTrue(chat.isCancelled());
        assertTrue(probe.isCompletedExceptionally());
        assertTrue(llm.askAsync(INPUT).join().isEmpty());
        ModelListFetcher.refreshInBackground();
        assertTrue(requests.isEmpty());

        LLMTransport.start(client, () -> config);
        LLMInterface.resetShutdownState();
        assertTrue(ModelListFetcher.getCachedModels().isEmpty());
        var resumed = llm.askAsync(INPUT);
        take().reply(200, ANSWER);
        assertEquals(Optional.of("hello"), resumed.get(2, TimeUnit.SECONDS));
    }

    @Test
    void limitsBothResponseBodiesWhileBytesArrive() throws Exception {
        var completion = llm.askAsync(INPUT);
        take().exceedLimit(512 * 1024);
        assertTrue(completion.get(2, TimeUnit.SECONDS).isEmpty());
        config = new LLMConfig(BASE, "configured", "z", 10_000);
        var discovery = ModelListFetcher.refreshAsync();
        take().exceedLimit(1024 * 1024);
        take().reply(200, MODELS);
        discovery.get(2, TimeUnit.SECONDS);
        assertEquals(List.of("a", "z"), ModelListFetcher.getCachedModels());
    }

    @Test
    void rejectsNonLoopbackUrlsWithoutResolvingOrSending() throws Exception {
        for (String base : List.of("https://example.invalid/v1", "http://192.0.2.1/v1",
                "http://localhost@192.0.2.1/v1", "http://[2001:db8::1]/v1")) {
            config = new LLMConfig(base, "configured", "model", 10_000);
            assertTrue(llm.askAsync(INPUT).get(2, TimeUnit.SECONDS).isEmpty());
        }
        assertTrue(requests.isEmpty());
        config = new LLMConfig("http://[::1]:9876/v1/", "configured", "model", 10_000);
        llm.askAsync(INPUT);
        assertEquals("/v1/chat/completions", take().request().uri().getPath());
    }

    private void startWithEmptyCatalog() throws Exception {
        ModelListFetcher.refreshInBackground();
        replyToProbes(NO_MODELS);
        awaitDiscoveryIdle();
        assertNull(ModelListFetcher.getWorkingBaseUrl());
    }

    private void replyToProbes(String configuredModels) throws InterruptedException {
        Exchange configured = take();
        assertEquals(BASE + "/models", configured.request().uri().toString());
        configured.reply(200, configuredModels);
        for (int port : List.of(1234, 8000)) {
            Exchange fallback = take();
            assertEquals(port, fallback.request().uri().getPort());
            assertEquals("/v1/models", fallback.request().uri().getPath());
            fallback.reply(200, NO_MODELS);
        }
    }

    private void awaitDiscoveryIdle() throws Exception {
        // Queue a barrier on the single discovery worker without requesting another refresh.
        assertTrue(LLMTransport.current().probe(2_000, false, call -> true).get(2, TimeUnit.SECONDS));
    }

    private Exchange take() throws InterruptedException {
        Exchange next = requests.poll(3, TimeUnit.SECONDS);
        assertNotNull(next, "Expected another mock HTTP request");
        return next;
    }

    private record Exchange(HttpRequest request, HttpResponse.BodyHandler<String> handler,
                            CompletableFuture<HttpResponse<String>> pending) {
        String authorization() {
            return request.headers().firstValue("Authorization").orElseThrow();
        }

        @SuppressWarnings("unchecked")
        void reply(int status, String body) {
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(status);
            when(response.body()).thenReturn(body);
            assertTrue(pending.complete(response));
        }

        void assertCancelled() {
            assertThrows(CancellationException.class, () -> pending.get(2, TimeUnit.SECONDS));
        }

        void exceedLimit(int limit) {
            var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
            var subscription = mock(Flow.Subscription.class);
            subscriber.onSubscribe(subscription);
            subscriber.onNext(List.of(ByteBuffer.allocate(limit)));
            assertFalse(subscriber.getBody().toCompletableFuture().isDone());
            subscriber.onNext(List.of(ByteBuffer.allocate(1)));
            var failure = assertThrows(ExecutionException.class,
                () -> subscriber.getBody().toCompletableFuture().get(2, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, failure.getCause());
            verify(subscription).cancel();
            pending.completeExceptionally(failure.getCause());
        }

        JsonObject json() throws Exception {
            var body = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription subscription) { body.onSubscribe(subscription); }
                public void onNext(ByteBuffer buffer) { body.onNext(List.of(buffer)); }
                public void onError(Throwable error) { body.onError(error); }
                public void onComplete() { body.onComplete(); }
            });
            return JsonParser.parseString(body.getBody().toCompletableFuture().get(2, TimeUnit.SECONDS))
                .getAsJsonObject();
        }
    }
}
