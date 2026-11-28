package com.neurobridge.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class AiClient {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record Options(String system, String model, Double temperature, Integer maxTokens,
                          String reasoningEffort, String imageDataUrl) {
        public Options(String system, String model, Double temperature, Integer maxTokens) {
            this(system, model, temperature, maxTokens, null, null);
        }

        public Options(String system, String model, Double temperature, Integer maxTokens, String reasoningEffort) {
            this(system, model, temperature, maxTokens, reasoningEffort, null);
        }
    }

    private AiClient() {}

    public static boolean isConfigured() {
        try {
            validateConfig(NeuroConfig.get());
            return true;
        } catch (AiException e) {
            return false;
        }
    }

    public static void requireConfigured() {
        validateConfig(NeuroConfig.get());
    }

    public static String ask(String prompt, Options options) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread()) throw new AiException("AI requests must run off the game thread.");
        if (prompt == null || prompt.isBlank()) throw new AiException("AI prompt is empty.");

        NeuroConfig config = NeuroConfig.get();
        URI endpoint = validateConfig(config);
        String key = apiKey(config, endpoint);
        String model = blank(options.model()) ? config.aiModel.trim() : options.model().trim();
        String reasoningEffort = blank(options.reasoningEffort())
                ? (config.aiReasoningEffort == null ? "" : config.aiReasoningEffort.trim())
                : options.reasoningEffort().trim();
        int maxTokens = options.maxTokens() == null ? config.aiMaxTokens : options.maxTokens();
        if (maxTokens < 1) throw new AiException("maxTokens must be positive.");
        Double temperature = options.temperature();
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2)) {
            throw new AiException("temperature must be between 0 and 2.");
        }

        JsonArray messages = new JsonArray();
        if (!blank(options.system())) messages.add(message("system", options.system()));
        messages.add(userMessage(prompt, options.imageDataUrl()));
        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.add("messages", messages);
        payload.addProperty("max_tokens", maxTokens);
        if (!reasoningEffort.isEmpty()) payload.addProperty("reasoning_effort", reasoningEffort);
        if (temperature != null) payload.addProperty("temperature", temperature);

        HttpRequest request;
        Duration timeout = Duration.ofSeconds(config.aiTimeoutSec);
        try {
            var builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));
            if (!key.isEmpty()) builder.header("Authorization", "Bearer " + key);
            request = builder.build();
        } catch (IllegalArgumentException e) {
            throw new AiException("Invalid AI endpoint or API key configuration.");
        }

        checkCancelled();
        ScriptEngine.consumeAiCall(config.aiMaxCallsPerScript);
        CompletableFuture<HttpResponse<String>> pending = null;
        try {
            pending = HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            checkCancelled();
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new AiException("AI endpoint returned HTTP " + status + ".");
            }
            String answer = readAnswer(response.body());
            return redact(answer, key);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("AI request cancelled.");
        } catch (TimeoutException e) {
            throw new AiException("AI request timed out.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof HttpTimeoutException) throw new AiException("AI request timed out.");
            throw new AiException("Could not contact the AI endpoint.");
        } catch (RuntimeException e) {
            if (e instanceof AiException failure) throw failure;
            throw new AiException("AI request failed.");
        } finally {
            if (pending != null) pending.cancel(true);
            ScriptEngine.resetScriptBudget();
        }
    }

    private static URI validateConfig(NeuroConfig config) {
        if (!config.aiEnabled) throw new AiException("AI is disabled in neurobridge.json.");
        URI endpoint;
        try {
            endpoint = URI.create(config.aiEndpoint == null ? "" : config.aiEndpoint.trim());
        } catch (IllegalArgumentException e) {
            throw new AiException("Invalid AI endpoint.");
        }
        boolean https = "https".equalsIgnoreCase(endpoint.getScheme());
        if ((!https && !"http".equalsIgnoreCase(endpoint.getScheme())) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getFragment() != null) {
            throw new AiException("AI endpoint must be an HTTP(S) URL without credentials or a fragment.");
        }
        if (!isLoopback(endpoint.getHost()) && !config.aiAllowNoApiKey && apiKey(config, endpoint).isEmpty()) {
            throw new AiException("AI endpoint requires an API key. Set NEUROBRIDGE_AI_KEY or aiApiKey.");
        }
        if (blank(config.aiModel)) throw new AiException("AI model is missing in neurobridge.json.");
        if (config.aiTimeoutSec < 1 || config.aiMaxTokens < 1 || config.aiMaxCallsPerScript < 0) {
            throw new AiException("Invalid AI timeout, token limit or script call limit.");
        }
        return endpoint;
    }

    private static String apiKey(NeuroConfig config, URI endpoint) {
        if (!blank(config.aiApiKey)) return config.aiApiKey.trim();
        // Local HTTP and explicitly keyless HTTP endpoints use only a key set in the mod config.
        if ("https".equalsIgnoreCase(endpoint.getScheme())
                || (!isLoopback(endpoint.getHost()) && !config.aiAllowNoApiKey)) {
            String key = System.getenv("NEUROBRIDGE_AI_KEY");
            if (!blank(key)) return key.trim();
        }
        return "";
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "[::1]".equals(host) || "[0:0:0:0:0:0:0:1]".equals(host);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public static String redactCredentials(String text) {
        text = redact(text, NeuroConfig.get().aiApiKey);
        return redact(text, System.getenv("NEUROBRIDGE_AI_KEY"));
    }

    private static String redact(String text, String credential) {
        if (blank(credential)) return text;
        String key = credential.trim();
        return text.replace("Bearer " + key, "[redacted]").replace(key, "[redacted]");
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    private static JsonObject userMessage(String prompt, String imageDataUrl) {
        if (blank(imageDataUrl)) return message("user", prompt);
        JsonArray parts = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", prompt);
        parts.add(textPart);

        JsonObject imagePart = new JsonObject();
        imagePart.addProperty("type", "image_url");
        JsonObject urlObj = new JsonObject();
        urlObj.addProperty("url", imageDataUrl.trim());
        imagePart.add("image_url", urlObj);
        parts.add(imagePart);

        JsonObject msg = new JsonObject();
        msg.addProperty("role", "user");
        msg.add("content", parts);
        return msg;
    }

    private static String readAnswer(String body) {
        var envelope = JsonParser.parseString(body);
        var choices = envelope.isJsonObject() ? envelope.getAsJsonObject().get("choices") : null;
        if (choices == null || !choices.isJsonArray() || choices.getAsJsonArray().isEmpty()) {
            throw new AiException("Invalid chat completion response from the AI endpoint.");
        }
        var choice = choices.getAsJsonArray().get(0);
        var message = choice.isJsonObject() ? choice.getAsJsonObject().get("message") : null;
        if (message == null || !message.isJsonObject()) {
            throw new AiException("Invalid chat completion response from the AI endpoint.");
        }
        var content = message.getAsJsonObject().get("content");
        if (content != null && content.isJsonPrimitive() && content.getAsJsonPrimitive().isString()) {
            String answer = content.getAsString();
            if (!answer.isBlank()) return answer;
        }
        throw new AiException("The AI model returned no final text. Check the model and token limit.");
    }

    private static void checkCancelled() {
        if (ScriptEngine.get().isAborted()) throw new AiException("AI request cancelled.");
    }

    public static final class AiException extends RuntimeException {
        public AiException(String message) {
            super(message);
        }
    }
}
