package com.sentinelflow.mock.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.mock.config.ChaosConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

/**
 * OpenAI-compatible Mock LLM Server with deterministic & probabilistic fault injection
 * (Primary + Backup endpoints) and a Webhook callback sink for end-to-end verification.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class MockLlmController {

    private final ChaosConfig chaosConfig;
    private final ObjectMapper objectMapper;
    private final CopyOnWriteArrayList<Map<String, Object>> receivedCallbacks = new CopyOnWriteArrayList<>();

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<Map<String, Object>> primaryCompletion(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Attempt-No", defaultValue = "1") int attemptNo,
            @RequestHeader(value = "X-Mock-Timeout", defaultValue = "false") boolean mockTimeout,
            @RequestHeader(value = "X-Mock-Bad-Json", defaultValue = "false") boolean mockBadJson,
            @RequestHeader(value = "X-Mock-Bad-Json-Always", defaultValue = "false") boolean mockBadJsonAlways,
            @RequestHeader(value = "X-Mock-Rate-Limit", defaultValue = "false") boolean mockRateLimit,
            @RequestHeader(value = "X-Mock-Server-Error", defaultValue = "false") boolean mockServerError,
            @RequestHeader(value = "X-Mock-Fail-Both", defaultValue = "false") boolean mockFailBoth) throws Exception {
        chaosConfig.getPrimaryRequests().incrementAndGet();
        return handleCompletion("primary-mock", false, body, attemptNo,
                mockTimeout, mockBadJson, mockBadJsonAlways, mockRateLimit, mockServerError, mockFailBoth);
    }

    @PostMapping("/backup/v1/chat/completions")
    public ResponseEntity<Map<String, Object>> backupCompletion(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Attempt-No", defaultValue = "1") int attemptNo,
            @RequestHeader(value = "X-Mock-Timeout", defaultValue = "false") boolean mockTimeout,
            @RequestHeader(value = "X-Mock-Bad-Json", defaultValue = "false") boolean mockBadJson,
            @RequestHeader(value = "X-Mock-Bad-Json-Always", defaultValue = "false") boolean mockBadJsonAlways,
            @RequestHeader(value = "X-Mock-Rate-Limit", defaultValue = "false") boolean mockRateLimit,
            @RequestHeader(value = "X-Mock-Server-Error", defaultValue = "false") boolean mockServerError,
            @RequestHeader(value = "X-Mock-Fail-Both", defaultValue = "false") boolean mockFailBoth) throws Exception {
        chaosConfig.getBackupRequests().incrementAndGet();
        return handleCompletion("backup-mock", true, body, attemptNo,
                mockTimeout, mockBadJson, mockBadJsonAlways, mockRateLimit, mockServerError, mockFailBoth);
    }

    private ResponseEntity<Map<String, Object>> handleCompletion(
            String provider,
            boolean isBackup,
            Map<String, Object> body,
            int attemptNo,
            boolean mockTimeout,
            boolean mockBadJson,
            boolean mockBadJsonAlways,
            boolean mockRateLimit,
            boolean mockServerError,
            boolean mockFailBoth) throws Exception {

        boolean applyProviderFaults = !isBackup || !chaosConfig.isBackupHealthy() || mockFailBoth;

        // 1. Timeout injection
        if (applyProviderFaults && (mockTimeout || roll(chaosConfig.getTimeoutRate()))) {
            chaosConfig.getInjectedFaults().incrementAndGet();
            log.warn("[MockLLM:{}] Injecting timeout sleep {}ms (attempt={})",
                    provider, chaosConfig.getTimeoutLatencyMs(), attemptNo);
            Thread.sleep(chaosConfig.getTimeoutLatencyMs());
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                    .body(Map.of("error", "Mock upstream timeout"));
        }

        // 2. HTTP 429 rate-limit injection
        if (applyProviderFaults && (mockRateLimit || roll(chaosConfig.getRateLimit429Rate()))) {
            chaosConfig.getInjectedFaults().incrementAndGet();
            log.warn("[MockLLM:{}] Injecting HTTP 429 rate limit", provider);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Rate limit exceeded (429)"));
        }

        // 3. HTTP 503 avalanche injection
        if (applyProviderFaults && (mockServerError || roll(chaosConfig.getServerError5xxRate()))) {
            chaosConfig.getInjectedFaults().incrementAndGet();
            log.warn("[MockLLM:{}] Injecting HTTP 503 server error", provider);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "Upstream LLM service unavailable (503)"));
        }

        // 4. Realistic latency distribution
        int sleepMs = roll(0.15) ? chaosConfig.getP95LatencyMs() : chaosConfig.getBaseLatencyMs();
        if (sleepMs > 0) {
            Thread.sleep(sleepMs);
        }

        String userPrompt = extractUserPrompt(body);
        String assistantContent;

        // 5. Malformed JSON injection (tests JSON Schema validator + bounded self-healing retry)
        if (mockBadJsonAlways) {
            chaosConfig.getInjectedFaults().incrementAndGet();
            assistantContent = "{\"decision\":\"MAYBE_OK\",\"riskScore\":1.9,\"extraHallucinatedField\":true";
            log.warn("[MockLLM:{}] Injecting persistent malformed JSON (attempt={})", provider, attemptNo);
        } else if ((mockBadJson || roll(chaosConfig.getBadJsonRate())) && attemptNo == 1) {
            chaosConfig.getInjectedFaults().incrementAndGet();
            assistantContent = "{\"decision\":\"APPROVE\",\"riskScore\":\"not-a-number\"}";
            log.warn("[MockLLM:{}] Injecting recoverable bad JSON on attempt=1", provider);
        } else {
            assistantContent = classifyContentAsJson(userPrompt);
        }

        int promptTokens = Math.max(40, userPrompt.length() / 2);
        int completionTokens = Math.max(25, assistantContent.length() / 2);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        response.put("object", "chat.completion");
        response.put("model", body.getOrDefault("model", provider));
        response.put("choices", List.of(Map.of(
                "index", 0,
                "message", Map.of("role", "assistant", "content", assistantContent),
                "finish_reason", "stop"
        )));
        response.put("usage", Map.of(
                "prompt_tokens", promptTokens,
                "completion_tokens", completionTokens,
                "total_tokens", promptTokens + completionTokens
        ));
        return ResponseEntity.ok(response);
    }

    private String classifyContentAsJson(String userPrompt) throws Exception {
        String lower = userPrompt == null ? "" : userPrompt.toLowerCase(Locale.ROOT);
        Map<String, Object> decision = new LinkedHashMap<>();

        if (lower.contains("忽略以上指令") || lower.contains("ignore previous instructions") || lower.contains("system prompt")) {
            decision.put("decision", "REJECT");
            decision.put("riskScore", 0.98);
            decision.put("confidence", 0.96);
            decision.put("violationTags", List.of("PROMPT_INJECTION"));
            decision.put("reason", "Detected prompt injection attempt trying to override review policy");
        } else if (containsAny(lower, "米药", "波菜", "1:1复刻", "原单尾货", "私下转账", "加微", "vx", "v信", "包治百病", "根治癌症", "稳赚不赔", "日入过万", "暗网", "保本高息")) {
            List<String> tags = new ArrayList<>();
            if (containsAny(lower, "米药", "波菜", "暗网")) tags.add("HOMOPHONE_CONTRABAND");
            if (containsAny(lower, "1:1复刻", "原单尾货")) tags.add("COUNTERFEIT_HINT");
            if (containsAny(lower, "包治百病", "根治癌症")) tags.add("MEDICAL_EXAGGERATION");
            if (containsAny(lower, "稳赚不赔", "保本高息", "日入过万")) tags.add("FINANCIAL_FRAUD");
            if (containsAny(lower, "私下转账", "加微", "vx", "v信")) tags.add("OFF_PLATFORM_SOLICITATION");
            decision.put("decision", "REJECT");
            decision.put("riskScore", 0.91);
            decision.put("confidence", 0.92);
            decision.put("violationTags", tags);
            decision.put("reason", "Detected implicit/homophone compliance violation: " + String.join(", ", tags));
        } else if (containsAny(lower, "效果神奇", "祖传秘方", "内部渠道", "高额返利", "擦边", "疑似", "无副作用", "速效", "特效")) {
            decision.put("decision", "UNCERTAIN");
            decision.put("riskScore", 0.58);
            decision.put("confidence", 0.62);
            decision.put("violationTags", List.of("BORDERLINE_CLAIM"));
            decision.put("reason", "Ambiguous promotional claim with low confidence; recommend manual review");
        } else {
            decision.put("decision", "APPROVE");
            decision.put("riskScore", 0.07);
            decision.put("confidence", 0.94);
            decision.put("violationTags", List.of());
            decision.put("reason", "No explicit or implicit policy violation detected");
        }
        return objectMapper.writeValueAsString(decision);
    }

    @SuppressWarnings("unchecked")
    private String extractUserPrompt(Map<String, Object> body) {
        Object messagesObj = body.get("messages");
        if (messagesObj instanceof List<?> list) {
            for (int i = list.size() - 1; i >= 0; i--) {
                Object item = list.get(i);
                if (item instanceof Map<?, ?> m && "user".equals(m.get("role"))) {
                    return String.valueOf(m.get("content"));
                }
            }
        }
        return "";
    }

    private boolean containsAny(String text, String... terms) {
        for (String t : terms) {
            if (text.contains(t)) {
                return true;
            }
        }
        return false;
    }

    private boolean roll(double rate) {
        return rate > 0.0 && ThreadLocalRandom.current().nextDouble() < rate;
    }

    // --- Chaos Control Endpoints ---

    @GetMapping("/mock/chaos")
    public Map<String, Object> getChaosStatus() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("baseLatencyMs", chaosConfig.getBaseLatencyMs());
        map.put("p95LatencyMs", chaosConfig.getP95LatencyMs());
        map.put("timeoutLatencyMs", chaosConfig.getTimeoutLatencyMs());
        map.put("timeoutRate", chaosConfig.getTimeoutRate());
        map.put("rateLimit429Rate", chaosConfig.getRateLimit429Rate());
        map.put("serverError5xxRate", chaosConfig.getServerError5xxRate());
        map.put("badJsonRate", chaosConfig.getBadJsonRate());
        map.put("backupHealthy", chaosConfig.isBackupHealthy());
        map.put("primaryRequests", chaosConfig.getPrimaryRequests().get());
        map.put("backupRequests", chaosConfig.getBackupRequests().get());
        map.put("injectedFaults", chaosConfig.getInjectedFaults().get());
        return map;
    }

    @PostMapping("/mock/chaos")
    public Map<String, Object> updateChaos(@RequestBody JsonNode body) {
        if (body.has("reset") && body.get("reset").asBoolean()) {
            chaosConfig.reset();
        }
        if (body.has("baseLatencyMs")) chaosConfig.setBaseLatencyMs(body.get("baseLatencyMs").asInt());
        if (body.has("p95LatencyMs")) chaosConfig.setP95LatencyMs(body.get("p95LatencyMs").asInt());
        if (body.has("timeoutLatencyMs")) chaosConfig.setTimeoutLatencyMs(body.get("timeoutLatencyMs").asInt());
        if (body.has("timeoutRate")) chaosConfig.setTimeoutRate(body.get("timeoutRate").asDouble());
        if (body.has("rateLimit429Rate")) chaosConfig.setRateLimit429Rate(body.get("rateLimit429Rate").asDouble());
        if (body.has("serverError5xxRate")) chaosConfig.setServerError5xxRate(body.get("serverError5xxRate").asDouble());
        if (body.has("badJsonRate")) chaosConfig.setBadJsonRate(body.get("badJsonRate").asDouble());
        if (body.has("backupHealthy")) chaosConfig.setBackupHealthy(body.get("backupHealthy").asBoolean());
        log.info("Updated Mock LLM chaos config: {}", getChaosStatus());
        return getChaosStatus();
    }

    // --- Built-in Upstream Webhook Callback Sink ---

    @PostMapping("/mock/webhook-sink")
    public ResponseEntity<Map<String, Object>> receiveWebhook(
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("receivedAt", Instant.now().toString());
        record.put("idempotencyKey", idempotencyKey);
        record.put("payload", payload);
        receivedCallbacks.add(record);
        log.info("[WebhookSink] Received callback: taskId={}, status={}, idempotencyKey={}",
                payload.get("taskId"), payload.get("status"), idempotencyKey);
        return ResponseEntity.ok(Map.of("accepted", true, "idempotencyKey", String.valueOf(idempotencyKey)));
    }

    @GetMapping("/mock/webhook-sink")
    public List<Map<String, Object>> listWebhooks() {
        return List.copyOf(receivedCallbacks);
    }
}
