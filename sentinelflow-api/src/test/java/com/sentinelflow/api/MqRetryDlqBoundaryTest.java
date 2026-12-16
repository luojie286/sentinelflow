package com.sentinelflow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sentinelflow.api.support.ApiIntegrationTestBase;
import com.sentinelflow.mq.consumer.ReviewTaskConsumerHandler;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * MQ 消费失败处理的边界语义测试 —— max-retries 边界、错误分类标签、DLQ 兜底守卫：
 * <p>
 * 1. 每次执行都失败的任务经 in-memory MQ 的延迟退避重试，retry_count 恰好推进到 max-retries=3，
 *    第 4 次尝试后进入 DLQ 兜底 MANUAL_REVIEW(与真实 RocketMQ 的 {@code RocketMqPipelineTest}
 *    验证同一套 {@code ReviewTaskConsumerHandler} 契约，但覆盖 api 默认测试剖面的 in-memory 路径)；<br>
 * 2. 失败必须按因果分类打标：限流打 [RateLimited]、其他执行错误打 [ExecutionError]；<br>
 * 3. DLQ 消息到达时：非终态任务进 MANUAL_REVIEW 兜底，已终态/已人工任务绝不被改写。
 */
@TestPropertySource(properties = {
        // 与 RocketMqPipelineTest 同理：429 风暴会提前打开 Sentinel 熔断器，让重试走
        // BlockException→降级矩阵而非 DLQ，调高阈值让本测试只验证重试/DLQ 契约
        "sentinelflow.llm.sentinel.min-request-amount=1000"
})
class MqRetryDlqBoundaryTest extends ApiIntegrationTestBase {

    @Autowired
    private ReviewTaskConsumerHandler consumerHandler;

    // ---------- 每次都失败 → 延迟退避重试耗尽 → DLQ → 人工兜底 ----------

    @Test
    void shouldExhaustInMemoryRetriesThenRouteToDlqManualReview() throws Exception {
        // 双侧 429：每次消费尝试都以 RateLimitExceededException 失败，重试不可能自愈
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "MQ_DLQ_001",
                "category", "GENERAL",
                "merchantId", "M_MQ_1",
                "content", "限量球鞋发售预告",
                "faultFlags", Map.of("mockRateLimit", true, "mockFailBoth", true)));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        // max-retries 边界：retry_count 恰好推进到 3，第 4 次尝试进 DLQ(in-memory 延迟 150/250/350ms)
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(row.get("status")).isEqualTo("MANUAL_REVIEW");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(3);
        assertThat((String) row.get("reason"))
                .contains("[DLQ Alert->ManualReview] Exhausted retries (4):")
                .contains("[RateLimited]")
                .contains("429");
    }

    // ---------- 非限流失败 → [ExecutionError] 标签 → 同样退避重试到 DLQ ----------

    @Test
    void shouldTagExecutionErrorsAndRequeueUntilDlq() throws Exception {
        // payload_json 是 MySQL JSON 列(必须合法 JSON)，用类型不匹配的 JSON
        // (faultFlags 是 Map 却给了字符串)让编排器反序列化必然失败：确定性非限流执行错误，
        // 且每次尝试都失败(区别于 failAfterLlm 的 crash-once 语义)
        String taskId = insertReviewTaskFixture("tsk_mq_execerr_001", "PENDING", "{\"faultFlags\": \"not-a-map\"}");
        ReviewTaskMessage msg = ReviewTaskMessage.builder()
                .taskId(taskId).bizType("PRODUCT").bizId("MQ_EXECERR_001")
                .queue("FAST").retryAttempt(0).build();

        consumerHandler.handleReviewMessage(msg, "TEST_TOPIC");

        // 同步段断言：首败后立即回队 PENDING，retry_count=1，错误按因果打 [ExecutionError] 标签
        Map<String, Object> afterFirstFailure = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(afterFirstFailure.get("status")).isEqualTo("PENDING");
        assertThat(((Number) afterFirstFailure.get("retry_count")).intValue()).isEqualTo(1);
        assertThat((String) afterFirstFailure.get("reason")).contains("[ExecutionError]");

        // 排空异步重试链路：3 次延迟退避重试全部失败后 DLQ 兜底
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(3);
        assertThat((String) row.get("reason")).contains("Exhausted retries (4):").contains("[ExecutionError]");
    }

    // ---------- DLQ 兜底守卫：只改写非终态任务，且绝不重复改写 ----------

    @Test
    void shouldApplyDlqFallbackExactlyOnceAndNeverOverwriteTerminalState() {
        String taskId = insertReviewTaskFixture("tsk_mq_dlq_001", "PENDING", "{}");

        consumerHandler.handleDlqMessage(ReviewTaskMessage.builder()
                .taskId(taskId).retryAttempt(3).lastError("[RateLimited] boom").build());

        // 非终态 → MANUAL_REVIEW 兜底，理由忠实拼接重试次数与最后错误
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(row.get("status")).isEqualTo("MANUAL_REVIEW");
        assertThat((String) row.get("reason"))
                .isEqualTo("[DLQ Alert->ManualReview] Exhausted retries (3): [RateLimited] boom");

        // 重复到达的 DLQ 消息不得改写已兜底的任务
        consumerHandler.handleDlqMessage(ReviewTaskMessage.builder()
                .taskId(taskId).retryAttempt(9).lastError("late duplicate").build());
        Map<String, Object> unchanged = jdbcTemplate.queryForMap(
                "SELECT status, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(unchanged.get("status")).isEqualTo("MANUAL_REVIEW");
        assertThat((String) unchanged.get("reason"))
                .isEqualTo("[DLQ Alert->ManualReview] Exhausted retries (3): [RateLimited] boom");

        // 已终态任务收到 DLQ 消息必须原样不动(绝不改判)
        String terminalTaskId = insertReviewTaskFixture("tsk_mq_dlq_002", "APPROVED", "{}");
        consumerHandler.handleDlqMessage(ReviewTaskMessage.builder()
                .taskId(terminalTaskId).retryAttempt(4).lastError("[ExecutionError] stale").build());
        Map<String, Object> terminal = jdbcTemplate.queryForMap(
                "SELECT status, reason FROM review_task WHERE task_id = ?", terminalTaskId);
        assertThat(terminal.get("status")).isEqualTo("APPROVED");
        assertThat(terminal.get("reason")).isNull();
    }

    // ---------- SQL 夹具：直接造存量任务行，避免摄入链路触发自动派发 ----------

    private String insertReviewTaskFixture(String taskId, String status, String payloadJson) {
        jdbcTemplate.update(
                "INSERT INTO review_task (task_id, biz_type, biz_id, content_hash, payload_json, status, retry_count, version) "
                        + "VALUES (?, 'PRODUCT', ?, ?, ?, ?, 0, 0)",
                taskId, "BIZ_" + taskId, "hash_" + taskId, payloadJson, status);
        return taskId;
    }
}
