package org.example.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.example.engine.ContextLineageService;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

public final class LlmAgentClient {

    public record LlmCompletionResponse(
            String jsonContent,
            String modelName,
            int promptTokens,
            int completionTokens,
            boolean fromCache
    ) {}

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final URI endpointUri;
    private final String apiKey;
    private final String defaultModelName;
    private final ModelRoutingPolicy routingPolicy;
    private final Path cacheDir;
    private final boolean cacheEnabled;

    public LlmAgentClient(
            ObjectMapper objectMapper,
            String endpointUrl,
            String apiKey,
            String defaultModelName,
            ModelRoutingPolicy routingPolicy,
            Path cacheDir,
            boolean cacheEnabled
    ) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.endpointUri = URI.create(Objects.requireNonNull(endpointUrl, "endpointUrl must not be null"));
        this.apiKey = apiKey;
        this.defaultModelName = Objects.requireNonNull(defaultModelName, "defaultModelName must not be null");
        this.routingPolicy = Objects.requireNonNull(routingPolicy, "routingPolicy must not be null");
        this.cacheDir = cacheDir;
        this.cacheEnabled = cacheEnabled && cacheDir != null;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public static LlmAgentClient fromEnvironment(ObjectMapper objectMapper) {
        String url = System.getenv().getOrDefault("LLM_API_URL", "https://api.openai.com/v1/chat/completions");
        String key = System.getenv("LLM_API_KEY");
        String defaultModel = System.getenv().getOrDefault("LLM_MODEL", "gpt-4.1-mini");
        ModelRoutingPolicy routing = ModelRoutingPolicy.fromEnvironment(defaultModel);
        Path cachePath = Path.of(System.getenv().getOrDefault("LLM_CACHE_DIR", "data/llm-cache"));
        boolean cacheOn = Boolean.parseBoolean(System.getenv().getOrDefault("LLM_CACHE_ENABLED", "true"));
        return new LlmAgentClient(objectMapper, url, key, defaultModel, routing, cachePath, cacheOn);
    }

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    public LlmCompletionResponse completeJson(String nodeKey, int planVersion, String systemPrompt, String userPayloadJson) {
        if (!isConfigured()) {
            throw new IllegalStateException("LLM_API_KEY is not set; configure LLM_API_KEY or use deterministic demo mode.");
        }

        String targetModel = routingPolicy.modelForNode(nodeKey, planVersion);
        String cacheKey = ContextLineageService.sha256Hex(
                nodeKey + "|" + targetModel + "|" + systemPrompt + "\n" + userPayloadJson
        );
        Path cacheFile = cacheDir == null ? null : cacheDir.resolve(cacheKey + ".json");

        if (cacheEnabled && cacheFile != null && Files.exists(cacheFile)) {
            try {
                JsonNode cached = objectMapper.readTree(Files.readString(cacheFile, StandardCharsets.UTF_8));
                return new LlmCompletionResponse(
                        cached.path("jsonContent").asText(),
                        cached.path("modelName").asText(targetModel),
                        cached.path("promptTokens").asInt(0),
                        cached.path("completionTokens").asInt(0),
                        true
                );
            } catch (IOException ignored) {
                // Fall through to fresh API call if cache entry is unreadable
            }
        }

        try {
            ObjectNode requestBody = objectMapper.createObjectNode();
            requestBody.put("model", targetModel);
            requestBody.put("temperature", 0.1);

            ObjectNode responseFormat = requestBody.putObject("response_format");
            responseFormat.put("type", "json_object");

            ArrayNode messages = requestBody.putArray("messages");
            ObjectNode sysMsg = messages.addObject();
            sysMsg.put("role", "system");
            sysMsg.put("content", systemPrompt + "\nRespond strictly with valid JSON only.");

            ObjectNode userMsg = messages.addObject();
            userMsg.put("role", "user");
            userMsg.put("content", userPayloadJson);

            String serializedBody = objectMapper.writeValueAsString(requestBody);

            HttpRequest request = HttpRequest.newBuilder(endpointUri)
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(serializedBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("LLM API returned HTTP " + response.statusCode() + ": " + response.body());
            }

            JsonNode root = objectMapper.readTree(response.body());
            String rawContent = root.path("choices").path(0).path("message").path("content").asText("");
            String cleanedJson = stripMarkdownFences(rawContent);

            JsonNode parsed = objectMapper.readTree(cleanedJson);
            String normalizedJson = objectMapper.writeValueAsString(parsed);

            int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
            int completionTokens = root.path("usage").path("completion_tokens").asInt(0);
            String actualModel = root.path("model").asText(targetModel);

            LlmCompletionResponse result = new LlmCompletionResponse(
                    normalizedJson, actualModel, promptTokens, completionTokens, false
            );

            if (cacheEnabled && cacheFile != null) {
                Files.createDirectories(cacheDir);
                ObjectNode cacheRecord = objectMapper.createObjectNode();
                cacheRecord.put("jsonContent", normalizedJson);
                cacheRecord.put("modelName", actualModel);
                cacheRecord.put("promptTokens", promptTokens);
                cacheRecord.put("completionTokens", completionTokens);
                Files.writeString(cacheFile, objectMapper.writeValueAsString(cacheRecord), StandardCharsets.UTF_8);
            }

            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for LLM response", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to call or parse LLM JSON response", ex);
        }
    }

    private static String stripMarkdownFences(String text) {
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return trimmed.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return trimmed;
    }
}
