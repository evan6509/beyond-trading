package com.beyondtrading.llm;

import com.beyondtrading.BeyondTradingMod;
import com.beyondtrading.config.LLMConfig;
import com.beyondtrading.config.ModConfig;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One client, request budget and model catalog per Minecraft server lifetime. */
final class LLMTransport {
    private static LLMTransport active;
    private static boolean stopped;

    static synchronized LLMTransport current() {
        if (active == null && !stopped) reset();
        return active;
    }

    static synchronized void reset() {
        if (active == null) {
            start(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build(), () -> ModConfig.get().llm);
        }
    }

    static void start(HttpClient client, Supplier<LLMConfig> config) {
        start(client, config, System::nanoTime);
    }

    static synchronized void start(HttpClient client, Supplier<LLMConfig> config, LongSupplier discoveryClock) {
        if (active != null) throw new IllegalStateException("LLM transport already running");
        stopped = false;
        active = new LLMTransport(client, config, discoveryClock);
    }

    static void stop() {
        LLMTransport old;
        synchronized (LLMTransport.class) {
            stopped = true;
            old = active;
            active = null;
        }
        if (old != null) old.shutdown();
    }

    private final HttpClient client;
    final Supplier<LLMConfig> config;
    final ModelListFetcher models;
    private final ThreadPoolExecutor completions = pool("completion", 2, 8);
    private final ThreadPoolExecutor discovery = pool("discovery", 1, 1);
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
        Thread.ofPlatform().daemon().name("BeyondTrading-deadline").factory());
    private final AtomicBoolean autonomousBusy = new AtomicBoolean();
    private final Set<CompletableFuture<?>> activeCalls = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    private LLMTransport(HttpClient client, Supplier<LLMConfig> config, LongSupplier discoveryClock) {
        this.client = client;
        this.config = config;
        this.models = new ModelListFetcher(this, discoveryClock);
        deadlines.setRemoveOnCancelPolicy(true);
    }

    private static ThreadPoolExecutor pool(String role, int threads, int queued) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queued),
            Thread.ofPlatform().daemon().name("BeyondTrading-" + role + "-", 1).factory());
    }

    private void shutdown() {
        synchronized (this) {
            closed = true;
        }
        activeCalls.forEach(call -> call.cancel(true));
        completions.shutdownNow();
        discovery.shutdownNow();
        deadlines.shutdownNow();
        client.shutdownNow();
    }

    @FunctionalInterface
    interface Operation<T> {
        T run(Call call) throws IOException, InterruptedException;
    }

    <T> CompletableFuture<T> complete(boolean player, int timeoutMs, T fallback, Operation<T> operation) {
        // Both workers can serve players. Autonomous decisions never occupy both
        // or build a backlog ahead of a player waiting for a response.
        return submit(completions, !player, timeoutMs, fallback, operation);
    }

    <T> CompletableFuture<T> probe(int timeoutMs, T fallback, Operation<T> operation) {
        return submit(discovery, false, timeoutMs, fallback, operation);
    }

    private synchronized <T> CompletableFuture<T> submit(ThreadPoolExecutor executor,
            boolean autonomous, int timeoutMs, T fallback, Operation<T> operation) {
        if (closed || timeoutMs <= 0 || (autonomous && !autonomousBusy.compareAndSet(false, true))) {
            return CompletableFuture.completedFuture(fallback);
        }
        Call call = new Call(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
        var result = new CompletableFuture<T>();
        var work = new FutureTask<Void>(() -> {
            try {
                T value = operation.run(call);
                result.complete(call.remaining() > 0 ? value : fallback);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result.complete(fallback);
            } catch (IOException | RuntimeException e) {
                if (!closed && !result.isDone()) BeyondTradingMod.LOGGER.debug("Local LLM call failed", e);
                result.complete(fallback);
            }
        }, null);

        activeCalls.add(result);
        // Include time in the queue. Interrupting FutureTask also wakes a worker
        // waiting for headers or the final body bytes in Call.send().
        var alarm = deadlines.schedule(() -> {
            call.abort(work);
            result.complete(fallback);
        }, call.remaining(), TimeUnit.NANOSECONDS);
        result.whenComplete((value, error) -> {
            alarm.cancel(false);
            if (result.isCancelled()) call.abort(work);
            executor.remove(work);
            if (autonomous) autonomousBusy.set(false);
            activeCalls.remove(result);
        });
        try {
            if (!result.isDone()) executor.execute(work);
        } catch (RejectedExecutionException full) {
            result.complete(fallback);
        }
        return result;
    }

    /** All attempts in an operation share the same monotonic deadline. */
    final class Call {
        private final long deadline;
        private volatile boolean aborted;
        private volatile CompletableFuture<?> pending;

        private Call(long deadline) {
            this.deadline = deadline;
        }

        private long remaining() {
            return deadline - System.nanoTime();
        }

        private void abort(FutureTask<?> work) {
            aborted = true;
            work.cancel(true);
            var exchange = pending;
            if (exchange != null) exchange.cancel(true);
        }

        HttpResponse<String> send(HttpRequest.Builder builder, int maxBytes, int attemptMs)
                throws IOException, InterruptedException {
            if (closed || aborted || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long budget = Math.min(remaining(), TimeUnit.MILLISECONDS.toNanos(attemptMs));
            if (budget <= 0) throw new HttpTimeoutException("Local LLM deadline expired");
            long end = System.nanoTime() + budget;
            HttpRequest request = builder.timeout(Duration.ofNanos(budget)).build();
            var exchange = client.sendAsync(request, HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), maxBytes));
            pending = exchange;
            try {
                if (closed || aborted) throw new InterruptedException();
                return exchange.get(end - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                throw new HttpTimeoutException("Local LLM response timed out");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException cause) throw cause;
                throw new IOException("Local LLM exchange failed", e.getCause());
            } finally {
                // Also cover an interrupt racing with registration of this exchange.
                if (!exchange.isDone()) exchange.cancel(true);
                pending = null;
            }
        }
    }

    record Endpoint(String baseUrl, String apiKey) {
        Endpoint {
            baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceFirst("/+$", "");
        }

        static Endpoint configured(LLMConfig config) {
            return new Endpoint(config.baseUrl(), config.apiKey());
        }

        HttpRequest.Builder request(String path) {
            URI uri = URI.create(baseUrl + path);
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !("http".equalsIgnoreCase(uri.getScheme())
                || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Invalid local LLM URL");
            }
            // Never resolve arbitrary host names or allow a proxy to see prompts or credentials.
            if ("localhost".equalsIgnoreCase(host)) {
                uri = URI.create(uri.getScheme() + "://127.0.0.1"
                    + (uri.getPort() == -1 ? "" : ":" + uri.getPort()) + uri.getRawPath());
            } else if (!InetAddress.ofLiteral(host).isLoopbackAddress()) {
                throw new IllegalArgumentException("LLM endpoint must be loopback");
            }
            var request = HttpRequest.newBuilder(uri);
            if (apiKey != null && !apiKey.isBlank()) request.header("Authorization", "Bearer " + apiKey);
            return request;
        }
    }
}
