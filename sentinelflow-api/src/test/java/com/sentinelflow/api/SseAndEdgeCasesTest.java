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
 * SSE 实时轨迹推送、工作台队列读取、TraceId 透传与错误契约测试 —— 全部走真实 HTTP 与真实事件总线。
 */
class SseAndEdgeCasesTest extends ApiIntegrationTestBase {

    // ---------- SSE：终态任务晚订阅 → 服务端回放节点快照与状态快照 ----------

    @Test
    void shouldReplayNodeSnapshotsAndStateOverSseOnLateSubscribe() throws Exception {
        // 硬规则短路场景可在 1s 内到达终态，随后 SSE 晚订阅必须回放历史轨迹
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "SSE_REPLAY_001",
                "category", "FASHION",
                "merchantId", "M_SSE_1",
                "content", "高仿A货奢侈品，支持刷单返现"));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("REJECTED"));

        List<String> events = readSseEvents("/api/v1/reviews/" + taskId + "/events", 6000);

        // 回放包含节点执行轨迹 + 任务状态快照，且快照携带真实终态
        assertThat(events).anySatisfy(e -> assertThat(e).contains("event:NODE_COMPLETED"));
        assertThat(events).anySatisfy(e -> assertThat(e).contains("event:TASK_SNAPSHOT"));
        String snapshot = events.stream()
                .filter(e -> e.contains("event:TASK_SNAPSHOT"))
                .findFirst()
                .orElseThrow();
        assertThat(snapshot).contains("REJECTED");
    }

    // ---------- SSE：实时推送 —— 订阅后人工裁决触发 LIVE 事件 ----------

    @Test
    void shouldPushLiveManualDecisionEventToSubscribedSseClient() throws Exception {
        // 医疗红线 → MANUAL_REVIEW 挂起(未终态，SSE 保持打开)
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "SSE_LIVE_001",
                "category", "MEDICAL",
                "merchantId", "M_SSE_2",
                "content", "温和草本润喉糖，日常舒缓咽喉不适"));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));

        // 先订阅并等到服务端快照回放(连接建立的确定性信号)，再触发人工裁决 → 事件总线实时推送 MANUAL_DECISION
        try (SseStream stream = openSse("/api/v1/reviews/" + taskId + "/events")) {
            await().atMost(10, TimeUnit.SECONDS).until(() ->
                    stream.events().stream().anyMatch(e -> e.contains("event:TASK_SNAPSHOT")));

            int version = getDetail(taskId).get("version").asInt();
            HttpResponse<String> decision = post("/api/v1/reviews/" + taskId + "/manual-decision",
                    MAPPER.writeValueAsString(Map.of(
                            "decision", "APPROVED",
                            "reason", "已核验经营资质",
                            "reviewer", "rev-sse",
                            "version", version)));
            assertThat(decision.statusCode()).isEqualTo(200);

            await().atMost(10, TimeUnit.SECONDS).until(() ->
                    stream.events().stream().anyMatch(e -> e.contains("event:MANUAL_DECISION")));
        }
    }

    // ---------- 错误契约：404 / 400 结构化错误码 ----------

    @Test
    void shouldReturnStructuredErrorsForUnknownTaskAndInvalidPayload() throws Exception {
        HttpResponse<String> notFound = get("/api/v1/reviews/tsk_not_exist");
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(MAPPER.readTree(notFound.body()).get("code").asText()).isEqualTo("TASK_NOT_FOUND");

        HttpResponse<String> badRequest = post("/api/v1/reviews", "{}");
        assertThat(badRequest.statusCode()).isEqualTo(400);
        assertThat(MAPPER.readTree(badRequest.body()).get("code").asText()).isEqualTo("VALIDATION_ERROR");
    }

    // ---------- TraceId 透传：上游指定的 X-Trace-Id 必须原样贯穿 ----------

    @Test
    void shouldEchoUpstreamTraceIdOnResponse() throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "SSE_TRACE_001",
                "category", "GENERAL",
                "merchantId", "M_SSE_3",
                "content", "不锈钢保温杯，长效保温"));

        HttpResponse<String> res = post("/api/v1/reviews", body, "it-trace-001");

        assertThat(res.headers().firstValue("X-Trace-Id")).contains("it-trace-001");
        assertThat(MAPPER.readTree(res.body()).get("traceId").asText()).isEqualTo("it-trace-001");

        // 异步链路排空后才能结束用例：否则在途任务泄漏到后续用例(清库后报"task not found"噪音，
        // 并可能污染 Mock LLM 调用计数差值断言)，见 ApiIntegrationTestBase 的隔离约定
        awaitTerminal(MAPPER.readTree(res.body()).get("taskId").asText());
    }

    // ---------- 工作台队列：人工复核待办列表 ----------

    @Test
    void shouldListManualReviewQueueForWorkbench() throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "SSE_QUEUE_001",
                "category", "MEDICAL",
                "merchantId", "M_SSE_4",
                "content", "草本足贴，养生保健"));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));

        HttpResponse<String> queue = get("/api/v1/reviews?status=MANUAL_REVIEW&limit=30");
        assertThat(queue.statusCode()).isEqualTo(200);
        assertThat(queue.body()).contains(taskId);
    }
}
