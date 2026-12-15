package com.sentinelflow.llm.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.util.TraceContext;
import com.sentinelflow.llm.config.LlmGatewayProperties;
import com.sentinelflow.llm.exception.LlmProviderException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible HTTP client using JDK 21 HttpClient with strict connect/read timeouts.
 * Works seamlessly against both SentinelFlow Mock LLM Server and real DeepSeek/Qwen/OpenAI endpoints.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenAiCompatibleLlmClient {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public RawLlmResponse chatCompletion(LlmGatewayProperties.ProviderConfig provider,
                                         String systemPrompt,
                                         String userPrompt,
                                         int attemptNo,
                                         Map<String, Object> faultFlags) {
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", provider.getModel());
            body.put("temperature", 0.1);
            body.put("response_format", Map.of("type", "json_object"));
            body.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)
            ));

            String payload = objectMapper.writeValueAsString(body);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(provider.getBaseUrl()))
                    .timeout(Duration.ofMillis(Math.max(1000, provider.getTimeoutMs())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + (provider.getApiKey() == null ? "" : provider.getApiKey()))
                    .header("X-Attempt-No", String.valueOf(attemptNo));

            String traceId = TraceContext.get();
            if (traceId != null && !traceId.isBlank()) {
                reqBuilder.header("X-Trace-Id", traceId);
            }
            if (faultFlags != null && !faultFlags.isEmpty()) {
                if (isTrue(faultFlags.get("mockTimeout"))) {
                    reqBuilder.header("X-Mock-Timeout", "true");
                }
                if (isTrue(faultFlags.get("mockBadJson"))) {
                    reqBuilder.header("X-Mock-Bad-Json", "true");
                }
                if (isTrue(faultFlags.get("mockRateLimit"))) {
                    reqBuilder.header("X-Mock-Rate-Limit", "true");
                }
                if (isTrue(faultFlags.get("mockServerError"))) {
                    reqBuilder.header("X-Mock-Server-Error", "true");
                }
                if (isTrue(faultFlags.get("mockFailBoth"))) {
                    reqBuilder.header("X-Mock-Fail-Both", "true");
                }
                if (isTrue(faultFlags.get("mockBadJsonAlways"))) {
                    reqBuilder.header("X-Mock-Bad-Json-Always", "true");
                }
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            int latencyMs = (int) (System.currentTimeMillis() - start);
            int status = response.statusCode();
            if (status == 429) {
                throw new LlmProviderException("Provider rate limited (HTTP 429) from " + provider.getName(), 429, true, false);
            }
            if (status >= 500 || status < 200 || status >= 300) {
                throw new LlmProviderException(
                        "Provider HTTP " + status + " from " + provider.getName() + ": " + truncate(response.body()),
                        status, false, false
                );
            }

            JsonNode root = objectMapper.readTree(response.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            int promptTokens = root.path("usage").path("prompt_tokens").asInt(estimateTokens(systemPrompt + userPrompt));
            int completionTokens = root.path("usage").path("completion_tokens").asInt(estimateTokens(content));

            return new RawLlmResponse(content, promptTokens, completionTokens, latencyMs);
        } catch (LlmProviderException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            throw new LlmProviderException("LLM call timed out after " + provider.getTimeoutMs() + "ms on " + provider.getName(), e, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmProviderException("LLM call interrupted on " + provider.getName(), e, false);
        } catch (Exception e) {
            throw new LlmProviderException("LLM call failed on " + provider.getName() + ": " + e.getMessage(), e, false);
        }
    }

    private boolean isTrue(Object val) {
        if (val instanceof Boolean b) {
            return b;
        }
        return val != null && "true".equalsIgnoreCase(String.valueOf(val));
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 1;
        }
        return Math.max(1, text.length() / 3);
    }

    private String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    public record RawLlmResponse(String content, int promptTokens, int completionTokens, int latencyMs) {
    }
}
