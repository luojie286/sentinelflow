package com.sentinelflow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sentinelflow.api.support.ApiIntegrationTestBase;
import com.sentinelflow.api.support.IntegrationTestStack;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 端到端集成测试 —— 全链路真实：
 * <p>
 * 真实 HTTP(内嵌 Tomcat) → 真实 REST/领域/FSM/LiteFlow 编排 → 真实 MySQL 8.0(Testcontainers + 生产 schema)
 * → 真实 Mock LLM 服务(HTTP 调用 + 真实规则评估 + X-Mock-* 故障注入) → 真实 Outbox/MQ/Webhook 回调链路。
 * <p>
 * 测试代码中没有手写假响应、没有内存假数据库、没有 mock 返回值；
 * 所有期望值独立取自 DESIGN.md 的业务契约，最终状态以真实数据库落库结果为准，
 * LLM 调用次数以 Mock LLM 服务自身的计数面板为准，而非测试内打点。
 */
class SentinelFlowIntegrationTest extends ApiIntegrationTestBase {

    // ---------- 场景 1：幂等摄入 + 硬规则短路(零 LLM 调用) ----------

    @Test
    void shouldEnforceIdempotentIngestionAndRuleShortCircuitWithoutTouchingLlm() throws Exception {
        int llmCallsBefore = IntegrationTestStack.mockLlmPrimaryCalls();

        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_RULE_001",
                "category", "FASHION",
                "merchantId", "M_STD_1",
                "content", "高仿A货奢华手提包，限时刷单返现",
                "callbackUrl", IntegrationTestStack.mockLlmBaseUrl() + "/mock/webhook-sink"));

        HttpResponse<String> first = post("/api/v1/reviews", body);
        assertThat(first.statusCode()).isEqualTo(202);
        JsonNode firstBody = MAPPER.readTree(first.body());
        assertThat(firstBody.get("idempotentHit").asBoolean()).isFalse();
        String taskId = firstBody.get("taskId").asText();

        // 完全相同的业务键重复提交必须命中幂等，返回同一个 taskId
        HttpResponse<String> second = post("/api/v1/reviews", body);
        assertThat(second.statusCode()).isEqualTo(200);
        JsonNode secondBody = MAPPER.readTree(second.body());
        assertThat(secondBody.get("idempotentHit").asBoolean()).isTrue();
        assertThat(secondBody.get("taskId").asText()).isEqualTo(taskId);

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            JsonNode detail = getDetail(taskId);
            assertThat(detail.get("status").asText()).isEqualTo("REJECTED");
            assertThat(detail.get("decisionSource").asText()).isEqualTo("RULE");
            assertThat(detail.get("llmAudits")).isEmpty();
        });

        // 硬规则短路真实发生在审计账本：Mock LLM 服务侧零调用
        assertThat(IntegrationTestStack.mockLlmPrimaryCalls() - llmCallsBefore).isZero();
        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM llm_audit_log WHERE task_id = ?", Integer.class, taskId);
        assertThat(auditCount).isZero();
    }

    // ---------- 场景 2：LLM 输出残缺 JSON 的有界自愈重试 ----------

    @Test
    void shouldSelfHealMalformedLlmOutputAndAuditBothAttempts() throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_HEAL_001",
                "category", "GENERAL",
                "merchantId", "M_STD_2",
                "content", "纯棉透气运动T恤，支持七天无理由退换",
                "faultFlags", Map.of("mockBadJson", true)));

        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            JsonNode detail = getDetail(taskId);
            assertThat(detail.get("status").asText()).isEqualTo("APPROVED");
            assertThat(detail.get("decisionSource").asText()).isEqualTo("LLM");
            JsonNode audits = detail.get("llmAudits");
            assertThat(audits.size()).isEqualTo(2);
            assertThat(audits.get(0).get("schemaValid").asInt()).isZero();
            assertThat(audits.get(1).get("schemaValid").asInt()).isEqualTo(1);
        });

        // 真实审计账本：第 1 次尝试格式违规、第 2 次自愈成功，attempt_no 与 schema_valid 忠实落库
        // (注意：MySQL Connector/J 把 TINYINT(1) 映射为 Boolean，断言需兼容两种驱动表示)
        List<Map<String, Object>> ledger = jdbcTemplate.queryForList(
                "SELECT attempt_no, schema_valid FROM llm_audit_log WHERE task_id = ? ORDER BY id", taskId);
        assertThat(ledger).hasSize(2);
        assertThat(((Number) ledger.get(0).get("attempt_no")).intValue()).isEqualTo(1);
        assertThat(asFlag(ledger.get(0).get("schema_valid"))).isZero();
        assertThat(((Number) ledger.get(1).get("attempt_no")).intValue()).isEqualTo(2);
        assertThat(asFlag(ledger.get(1).get("schema_valid"))).isEqualTo(1);
    }

    // ---------- 场景 3：下游宕机后断点续跑，LLM 绝不重复调用 ----------

    @Test
    void shouldResumeFromCheckpointWithoutReinvokingLlmAfterDownstreamCrash() throws Exception {
        int llmCallsBefore = IntegrationTestStack.mockLlmPrimaryCalls();

        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_CKPT_001",
                "category", "GENERAL",
                "merchantId", "M_STD_3",
                "content", "手工编织实木小茶几，北欧简约设计",
                "faultFlags", Map.of("failAfterLlm", true)));

        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(12, TimeUnit.SECONDS).untilAsserted(() -> {
            JsonNode detail = getDetail(taskId);
            assertThat(detail.get("status").asText()).isEqualTo("APPROVED");
            assertThat(detail.get("retryCount").asInt()).isEqualTo(1);
            assertThat(detail.get("llmAudits").size()).isEqualTo(1);
        });

        // Mock LLM 服务侧计数：崩溃前后合计只调用了 1 次(节点快照断点续跑，不重打 LLM)
        assertThat(IntegrationTestStack.mockLlmPrimaryCalls() - llmCallsBefore).isEqualTo(1);
        Integer llmNodeSucceeded = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM node_execution_log WHERE task_id = ? "
                        + "AND node_id = 'llmGatewayNode' AND node_status = 'SUCCEEDED'",
                Integer.class, taskId);
        assertThat(llmNodeSucceeded).isEqualTo(1);
    }

    // ---------- 场景 4：医疗红线进人工复核 + 乐观锁 + 真实 Webhook 回调闭环 ----------

    @Test
    @SuppressWarnings("unchecked")
    void shouldRouteMedicalRedlineToManualReviewLockAndDeliverCallback() throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "IT_MANUAL_001",
                "category", "MEDICAL",
                "merchantId", "M_STD_4",
                "content", "温和草本润喉糖，日常舒缓咽喉不适",
                "callbackUrl", IntegrationTestStack.mockLlmBaseUrl() + "/mock/webhook-sink"));

        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));

        int currentVersion = getDetail(taskId).get("version").asInt();

        // 过期版本裁决 → 409 乐观锁冲突
        HttpResponse<String> stale = post("/api/v1/reviews/" + taskId + "/manual-decision",
                MAPPER.writeValueAsString(Map.of(
                        "decision", "APPROVED",
                        "reason", "stale version test",
                        "reviewer", "rev-A",
                        "version", currentVersion - 1)));
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(MAPPER.readTree(stale.body()).get("code").asText()).isEqualTo("OPTIMISTIC_LOCK_CONFLICT");

        // 正确版本裁决 → 终态 APPROVED / MANUAL
        HttpResponse<String> decided = post("/api/v1/reviews/" + taskId + "/manual-decision",
                MAPPER.writeValueAsString(Map.of(
                        "decision", "APPROVED",
                        "reason", "已核验医疗器械经营资质",
                        "reviewer", "rev-B",
                        "version", currentVersion)));
        assertThat(decided.statusCode()).isEqualTo(200);
        JsonNode decidedBody = MAPPER.readTree(decided.body());
        assertThat(decidedBody.get("status").asText()).isEqualTo("APPROVED");
        assertThat(decidedBody.get("decisionSource").asText()).isEqualTo("MANUAL");

        // 终态后重复裁决 → 409 非法状态迁移
        HttpResponse<String> duplicate = post("/api/v1/reviews/" + taskId + "/manual-decision",
                MAPPER.writeValueAsString(Map.of(
                        "decision", "REJECTED",
                        "reason", "duplicate submit",
                        "reviewer", "rev-C",
                        "version", currentVersion)));
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(MAPPER.readTree(duplicate.body()).get("code").asText()).isEqualTo("ILLEGAL_STATE_TRANSITION");

        // 真实回调闭环：RESULT_CALLBACK 消息表 → 真实 HTTP POST → Mock LLM 的真实 Webhook 接收器
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            List<Map<String, Object>> sink = IntegrationTestStack.webhookSinkRecords();
            assertThat(sink).anySatisfy(record -> {
                Map<String, Object> payload = (Map<String, Object>) record.get("payload");
                assertThat(payload.get("taskId")).isEqualTo(taskId);
                assertThat(payload.get("status")).isEqualTo("APPROVED");
                assertThat(payload.get("decisionSource")).isEqualTo("MANUAL");
                assertThat(record.get("idempotencyKey")).isNotNull();
            });
        });

        // 消息表闭环：RESULT_CALLBACK 事件真实派发成功并标记 SENT
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            Integer sent = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? "
                            + "AND event_type = 'RESULT_CALLBACK' AND status = 'SENT'",
                    Integer.class, taskId);
            assertThat(sent).isEqualTo(1);
        });
    }

    private static int asFlag(Object dbValue) {
        if (dbValue instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        return ((Number) dbValue).intValue();
    }
}
