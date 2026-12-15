package com.sentinelflow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SentinelFlowIntegrationTest {

    private static HttpServer stubLlmServer;
    private static final AtomicInteger stubLlmCalls = new AtomicInteger(0);
    private static final AtomicInteger webhookCallbacks = new AtomicInteger(0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startStubServer() throws Exception {
        stubLlmServer = HttpServer.create(new InetSocketAddress(0), 0);

        stubLlmServer.createContext("/v1/chat/completions", exchange -> {
            stubLlmCalls.incrementAndGet();
            String attemptHeader = exchange.getRequestHeaders().getFirst("X-Attempt-No");
            String badJsonHeader = exchange.getRequestHeaders().getFirst("X-Mock-Bad-Json");
            int attempt = attemptHeader == null ? 1 : Integer.parseInt(attemptHeader);

            String assistantContent;
            if ("true".equalsIgnoreCase(badJsonHeader) && attempt == 1) {
                assistantContent = "{\"decision\":\"BROKEN\",\"riskScore\":\"NaN\"}";
            } else {
                assistantContent = "{\"decision\":\"APPROVE\",\"riskScore\":0.08,\"confidence\":0.94,\"violationTags\":[],\"reason\":\"Stub LLM approved\"}";
            }
            String resp = "{\"id\":\"stub-1\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                    + new ObjectMapper().writeValueAsString(assistantContent)
                    + "}}],\"usage\":{\"prompt_tokens\":60,\"completion_tokens\":30}}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        stubLlmServer.createContext("/webhook", exchange -> {
            webhookCallbacks.incrementAndGet();
            byte[] bytes = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        stubLlmServer.start();
    }

    @AfterAll
    static void stopStubServer() {
        if (stubLlmServer != null) {
            stubLlmServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        int port = stubLlmServer.getAddress().getPort();
        registry.add("sentinelflow.llm.primary.base-url", () -> "http://localhost:" + port + "/v1/chat/completions");
        registry.add("sentinelflow.llm.backup.base-url", () -> "http://localhost:" + port + "/v1/chat/completions");
    }

    @Test
    void shouldEnforceIdempotentIngestionAndRuleShortCircuit() throws Exception {
        String reqBody = objectMapper.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_RULE_001",
                "category", "FASHION",
                "merchantId", "M_STD_1",
                "content", "高仿A货奢华手提包，限时刷单返现",
                "callbackUrl", "http://localhost:" + stubLlmServer.getAddress().getPort() + "/webhook"
        ));

        MvcResult first = mockMvc.perform(post("/api/v1/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.idempotentHit").value(false))
                .andReturn();

        String taskId = objectMapper.readTree(first.getResponse().getContentAsString()).get("taskId").asText();

        // Second identical submission must hit idempotency and return the exact same taskId
        mockMvc.perform(post("/api/v1/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentHit").value(true))
                .andExpect(jsonPath("$.taskId").value(taskId));

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/reviews/" + taskId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("REJECTED"))
                        .andExpect(jsonPath("$.decisionSource").value("RULE"))
                        .andExpect(jsonPath("$.llmAudits.length()").value(0))
        );
    }

    @Test
    void shouldSelfHealMalformedJsonOutputWithinBoundedRetries() throws Exception {
        String reqBody = objectMapper.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_HEAL_001",
                "category", "GENERAL",
                "merchantId", "M_STD_2",
                "content", "纯棉透气运动T恤，支持七天无理由退换",
                "faultFlags", Map.of("mockBadJson", true)
        ));

        MvcResult res = mockMvc.perform(post("/api/v1/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isAccepted())
                .andReturn();
        String taskId = objectMapper.readTree(res.getResponse().getContentAsString()).get("taskId").asText();

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/reviews/" + taskId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("APPROVED"))
                        .andExpect(jsonPath("$.decisionSource").value("LLM"))
                        .andExpect(jsonPath("$.llmAudits.length()").value(2))
                        .andExpect(jsonPath("$.llmAudits[0].schemaValid").value(0))
                        .andExpect(jsonPath("$.llmAudits[1].schemaValid").value(1))
        );
    }

    @Test
    void shouldResumeFromCheckpointWithoutReinvokingLlmAfterDownstreamCrash() throws Exception {
        int callsBefore = stubLlmCalls.get();
        String reqBody = objectMapper.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_CKPT_001",
                "category", "GENERAL",
                "merchantId", "M_STD_3",
                "content", "手工编织实木小茶几，北欧简约设计",
                "faultFlags", Map.of("failAfterLlm", true)
        ));

        MvcResult res = mockMvc.perform(post("/api/v1/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isAccepted())
                .andReturn();
        String taskId = objectMapper.readTree(res.getResponse().getContentAsString()).get("taskId").asText();

        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/reviews/" + taskId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("APPROVED"))
                        .andExpect(jsonPath("$.retryCount").value(1))
                        .andExpect(jsonPath("$.llmAudits.length()").value(1))
        );

        // LLM must have been called strictly ONCE across both attempts thanks to node_execution_log checkpoint
        assertThat(stubLlmCalls.get() - callsBefore).isEqualTo(1);
    }

    @Test
    void shouldRouteMedicalRedlineToManualReviewAndEnforceOptimisticLock() throws Exception {
        String reqBody = objectMapper.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_MANUAL_001",
                "category", "MEDICAL",
                "merchantId", "M_STD_4",
                "content", "温和草本润喉糖，日常舒缓咽喉不适"
        ));

        MvcResult res = mockMvc.perform(post("/api/v1/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isAccepted())
                .andReturn();
        String taskId = objectMapper.readTree(res.getResponse().getContentAsString()).get("taskId").asText();

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/reviews/" + taskId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("MANUAL_REVIEW"))
        );

        MvcResult detailRes = mockMvc.perform(get("/api/v1/reviews/" + taskId)).andReturn();
        JsonNode detail = objectMapper.readTree(detailRes.getResponse().getContentAsString());
        int currentVersion = detail.get("version").asInt();

        // Stale version must fail with 409 OPTIMISTIC_LOCK_CONFLICT
        mockMvc.perform(post("/api/v1/reviews/" + taskId + "/manual-decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVED",
                                "reason", "stale version test",
                                "reviewer", "rev-A",
                                "version", currentVersion - 1
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"));

        // Correct version succeeds -> APPROVED
        mockMvc.perform(post("/api/v1/reviews/" + taskId + "/manual-decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVED",
                                "reason", "Verified medical certificate",
                                "reviewer", "rev-B",
                                "version", currentVersion
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decisionSource").value("MANUAL"));

        // Duplicate decision after terminal state must fail with 409 ILLEGAL_STATE_TRANSITION
        mockMvc.perform(post("/api/v1/reviews/" + taskId + "/manual-decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "REJECTED",
                                "reason", "duplicate submit",
                                "reviewer", "rev-C",
                                "version", currentVersion
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"));
    }
}
