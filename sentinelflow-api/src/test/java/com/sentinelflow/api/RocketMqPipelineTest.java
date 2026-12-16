package com.sentinelflow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sentinelflow.api.support.ApiIntegrationTestBase;
import com.sentinelflow.api.support.IntegrationTestStack;
import com.sentinelflow.api.support.RocketMqTestStack;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 真实 RocketMQ 生产/消费流水线测试 —— 补齐 mq 模块 0% 覆盖的最大空洞：
 * <p>
 * Testcontainers 启动真实 NameSrv + Broker(复用生产 broker.conf)，
 * {@code sentinelflow.mq.mode=rocketmq} 激活真实的
 * {@code RocketMqReviewProducer} / {@code RocketMqReviewConsumers} /
 * {@code ReviewTaskConsumerHandler}，走完整链路：
 * 摄入 → Outbox → 真实 MQ 生产 → 真实 Broker → 真实 MQ 消费 → 消费者处理器 → LiteFlow 编排 → 终态。
 */
@TestPropertySource(properties = {
        "sentinelflow.mq.mode=rocketmq",
        // 延迟重试用最小延迟级别档(实测投递耗时约 10s，受 broker 定时器粒度影响；生产用 [3,4,6] 更长)
        "sentinelflow.mq.delay-levels=1,1,1",
        // 熔断隔离：Sentinel 是进程级全局状态，429 风暴会把熔断器提前打开(默认 min-request-amount=3)，
        // 导致最后—次重试走 BlockException→降级矩阵→APPROVED 而非 DLQ。调高阈值让本测试只验证重试/DLQ 契约，
        // 熔断打开后的降级行为由 ArbitrateNodeMatrixTest 的降级矩阵用例覆盖
        "sentinelflow.llm.sentinel.min-request-amount=1000"
})
class RocketMqPipelineTest extends ApiIntegrationTestBase {

    @DynamicPropertySource
    static void realRocketMqProperties(DynamicPropertyRegistry registry) {
        RocketMqTestStack.start();
        registry.add("sentinelflow.mq.namesrv-addr", RocketMqTestStack::namesrvAddr);
    }

    // ---------- 快队列全链路：Outbox → 生产 → Broker → 消费 → 编排 → 终态 ----------

    @Test
    void shouldProcessReviewThroughRealRocketMqPipeline() throws Exception {
        int llmCallsBefore = IntegrationTestStack.mockLlmPrimaryCalls();

        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "RMQ_FAST_001",
                "category", "GENERAL",
                "merchantId", "M_RMQ_1",
                "content", "轻便折叠旅行背包，多色可选"));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        // 消息必须经真实 Broker 投递到真实消费者后完成整条编排链
        // (等待窗口预留 broker 消费者热身 ~20s + 投递 + 编排耗时)
        await().atMost(60, TimeUnit.SECONDS).untilAsserted(() -> {
            JsonNode detail = getDetail(taskId);
            assertThat(detail.get("status").asText()).isEqualTo("APPROVED");
            assertThat(detail.get("decisionSource").asText()).isEqualTo("LLM");
        });

        assertThat(IntegrationTestStack.mockLlmPrimaryCalls() - llmCallsBefore).isEqualTo(1);
        Integer llmNode = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM node_execution_log WHERE task_id = ? "
                        + "AND node_id = 'llmGatewayNode' AND node_status = 'SUCCEEDED'",
                Integer.class, taskId);
        assertThat(llmNode).isEqualTo(1);
    }

    // ---------- 执行崩溃 → 延迟重试消息 → 慢队列消费恢复(断点续跑不重打 LLM) ----------

    @Test
    void shouldDelayRetryAfterCrashAndResumeWithoutReinvokingLlm() throws Exception {
        int llmCallsBefore = IntegrationTestStack.mockLlmPrimaryCalls();

        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "RMQ_RETRY_001",
                "category", "GENERAL",
                "merchantId", "M_RMQ_2",
                "content", "手工编织藤椅，自然材质",
                "faultFlags", Map.of("failAfterLlm", true)));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        // 等待窗口 = 消费者热身(~20s) + 崩溃重投延迟投递(~10s) + 恢复执行，必须宽裕
        await().atMost(60, TimeUnit.SECONDS).untilAsserted(() -> {
            JsonNode detail = getDetail(taskId);
            assertThat(detail.get("status").asText()).isEqualTo("APPROVED");
            assertThat(detail.get("retryCount").asInt()).isEqualTo(1);
            assertThat(detail.get("llmAudits").size()).isEqualTo(1);
        });

        // 崩溃 → sendDelayedRetry → 真实 Broker 延迟投递 → 慢队列消费恢复：
        // 跨 MQ 重投的断点续跑仍然只调用 1 次 LLM
        assertThat(IntegrationTestStack.mockLlmPrimaryCalls() - llmCallsBefore).isEqualTo(1);
    }

    // ---------- 双侧限流 → 指数退避重试 → 耗尽进 DLQ → 人工兜底 ----------

    @Test
    void shouldBackoffRetryOnDualRateLimitThenRouteToDlqManualReview() throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "bizType", "PRODUCT",
                "bizId", "RMQ_DLQ_001",
                "category", "GENERAL",
                "merchantId", "M_RMQ_3",
                "content", "限量球鞋发售预告",
                "faultFlags", Map.of("mockRateLimit", true, "mockFailBoth", true)));
        HttpResponse<String> res = post("/api/v1/reviews", body);
        assertThat(res.statusCode()).isEqualTo(202);
        String taskId = MAPPER.readTree(res.body()).get("taskId").asText();

        // 每次消费都双侧 429：重试退避(限流语义) → max-retries=3 耗尽 → DLQ → MANUAL_REVIEW
        // (等待窗口 = 热身 + 3 轮延迟重投，每轮投递实测约 10s)
        await().atMost(90, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(getDetail(taskId).get("status").asText()).isEqualTo("MANUAL_REVIEW"));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(row.get("status")).isEqualTo("MANUAL_REVIEW");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(3);
        assertThat((String) row.get("reason")).contains("DLQ").contains("RateLimited");
    }
}
