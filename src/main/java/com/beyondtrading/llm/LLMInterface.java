package com.beyondtrading.llm;

import com.beyondtrading.config.LLMConfig;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public class LLMInterface {
    private static final Gson GSON = new Gson();
    private static final int MAX_COMPLETION_BYTES = 512 * 1024;
    private static final int STRUCTURED_MAX_TOKENS = 4_096;
    // Hidden reasoning and the final message share the completion budget.
    private static final int THINKING_MAX_TOKENS = 8_192;

    public static void beginShutdown() {
        LLMTransport.stop();
    }

    public static void resetShutdownState() {
        LLMTransport.reset();
    }

    public CompletableFuture<Optional<String>> askAsync(List<Map<String, String>> messages) {
        return submit(messages, true, false, Function.identity());
    }

    public CompletableFuture<Optional<LLMResponse>> chatAsync(
            List<Map<String, String>> messages, boolean playerInitiated) {
        return submit(messages, playerInitiated, true, LLMResponseParser::parse);
    }

    public Optional<String> ask(List<Map<String, String>> messages) {
        return askAsync(messages).join();
    }

    public Optional<LLMResponse> chatStructured(List<Map<String, String>> messages) {
        return chatAsync(messages, false).join();
    }

    private static <T> CompletableFuture<Optional<T>> submit(List<Map<String, String>> messages,
            boolean player, boolean structured, Function<String, T> parse) {
        var transport = LLMTransport.current();
        if (transport == null) return CompletableFuture.completedFuture(Optional.empty());
        var snapshot = messages.stream().map(Map::copyOf).toList();
        int timeout = transport.config.get().timeoutMs();
        return transport.complete(player, timeout, Optional.empty(), call -> {
            var config = transport.config.get();
            var catalog = transport.models.snapshot(config);
            try {
                return request(call, catalog, config, snapshot, structured).map(parse);
            } catch (IOException e) {
                if (e instanceof ConnectException || e instanceof ModelNotFoundException
                        || catalog.detected() != null) {
                    transport.models.recover(catalog);
                }
                throw e;
            }
        });
    }

    private static final class ModelNotFoundException extends IOException {
        ModelNotFoundException() {
            super("Local model or endpoint no longer available");
        }
    }

    private static Optional<String> request(LLMTransport.Call call, ModelListFetcher.Catalog catalog,
            LLMConfig config, List<Map<String, String>> messages, boolean structured)
            throws IOException, InterruptedException {
        JsonObject body = buildBody(config, catalog.models(), messages, structured);
        boolean compact = false;
        while (true) {
            var request = catalog.endpoint().request("/chat/completions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
            var response = call.send(request, MAX_COMPLETION_BYTES, config.timeoutMs());
            int status = response.statusCode();
            if (status == 200) {
                var root = JsonParser.parseString(response.body()).getAsJsonObject();
                var choices = root.getAsJsonArray("choices");
                if (choices == null || choices.isEmpty()) return Optional.empty();
                var message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
                if (message == null) return Optional.empty();
                var answer = extractMessageContent(message);
                if (answer.isPresent() || !reasoningIsEnabled(body)) return answer;
                // Some thinking models consume the entire budget before the final message.
                body.addProperty("reasoning_effort", "none");
                continue;
            }

            // Negotiate only rejected options. A failed connection, timeout, server
            // error or unparseable success must never re-submit a completion.
            if (status == 404) throw new ModelNotFoundException();
            if (status != 400 && status != 422 && status != 413) return Optional.empty();
            String detail = response.body().toLowerCase(Locale.ROOT);
            if (status == 413 || contextRejected(detail)) {
                if (compact) return Optional.empty();
                compact = true;
                body.add("messages", GSON.toJsonTree(PromptContext.compactMessages(messages, 8_000)));
                body.addProperty("max_tokens", 1_024);
                if (reasoningIsEnabled(body)) body.addProperty("reasoning_effort", "none");
            } else if (detail.contains("response_format") || detail.contains("response format")
                    || detail.contains("json_schema") || detail.contains("json_object")) {
                if (body.remove("response_format") == null) return Optional.empty();
            } else if (detail.contains("reasoning") || detail.contains("thinking")) {
                if (!relaxReasoning(body)) return Optional.empty();
            } else if (detail.contains("unsupported parameter") || detail.contains("unknown parameter")
                    || detail.contains("unrecognized request argument")) {
                if (!relaxReasoning(body) && body.remove("response_format") == null) return Optional.empty();
            } else {
                return Optional.empty();
            }
        }
    }

    private static boolean contextRejected(String detail) {
        return detail.contains("context") || detail.contains("max_tokens") || detail.contains("max_model_len")
            || detail.contains("too many tokens") || detail.contains("token limit")
            || detail.contains("prompt is too long") || detail.contains("n_ctx");
    }

    private static boolean relaxReasoning(JsonObject body) {
        if (!body.has("reasoning_effort")) return false;
        if ("on".equals(body.get("reasoning_effort").getAsString())) {
            body.addProperty("reasoning_effort", "low");
        } else {
            body.remove("reasoning_effort");
        }
        return true;
    }

    private static JsonObject buildBody(LLMConfig config, List<String> models,
            List<Map<String, String>> messages, boolean structured) {
        JsonObject body = new JsonObject();
        String model = config.model();
        if (!models.isEmpty() && !models.contains(model)) model = models.getFirst();
        body.addProperty("model", model);
        body.add("messages", GSON.toJsonTree(messages));
        body.addProperty("temperature", 0.7);
        body.addProperty("stream", false);
        String effort = config.reasoningEffort();
        if (!"auto".equals(effort)) {
            body.addProperty("reasoning_effort", "off".equals(effort) ? "none" : effort);
        }
        body.addProperty("max_tokens", reasoningIsEnabled(body) ? THINKING_MAX_TOKENS
            : structured ? STRUCTURED_MAX_TOKENS : 2_048);
        if (structured) {
            // LM Studio accepts text mode. The prompt and parser enforce the JSON contract.
            JsonObject fmt = new JsonObject();
            fmt.addProperty("type", "text");
            body.add("response_format", fmt);
        }
        return body;
    }

    private static boolean reasoningIsEnabled(JsonObject body) {
        return body.has("reasoning_effort") && !"none".equals(body.get("reasoning_effort").getAsString());
    }

    private static Optional<String> extractMessageContent(JsonObject message) {
        JsonElement content = message.get("content");
        if (content == null || content.isJsonNull()) return Optional.empty();
        if (content.isJsonPrimitive()) {
            String text = content.getAsString();
            return text.isBlank() ? Optional.empty() : Optional.of(text);
        }
        if (!content.isJsonArray()) return Optional.empty();

        StringBuilder text = new StringBuilder();
        for (JsonElement part : content.getAsJsonArray()) {
            if (part.isJsonPrimitive()) {
                text.append(part.getAsString());
            } else if (part.isJsonObject() && part.getAsJsonObject().has("text")) {
                JsonElement value = part.getAsJsonObject().get("text");
                if (value.isJsonPrimitive()) text.append(value.getAsString());
            }
        }
        String result = text.toString();
        return result.isBlank() ? Optional.empty() : Optional.of(result);
    }
}
