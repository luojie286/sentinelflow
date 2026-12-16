package com.sentinelflow.api;

import com.sentinelflow.api.support.ApiIntegrationTestBase;
import com.sentinelflow.api.support.IntegrationTestStack;
import com.sentinelflow.domain.service.OutboxRelayJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OutboxRelayJob 补偿扫描测试 —— 覆盖"即时派发失败后，定时补偿重投"的真实语义：
 * 事件行经真实 HTTP 派发(成功标记 SENT / 失败退避 markRetry / 耗尽 markDead)。
 * <p>
 * 测试配置里 relay 定时任务是关闭的(避免干扰其他用例)，这里调用真实 Bean 的扫描入口并手工开关，
 * 事件行采用 SQL 夹具模拟"待补偿"的真实存量状态。
 */
class OutboxRelayTest extends ApiIntegrationTestBase {

    private static final String DEAD_ENDPOINT = "http://127.0.0.1:1/unreachable";

    @Autowired
    private OutboxRelayJob outboxRelayJob;

    @BeforeEach
    void enableRelayJob() {
        ReflectionTestUtils.setField(outboxRelayJob, "enabled", true);
    }

    @AfterEach
    void disableRelayJob() {
        ReflectionTestUtils.setField(outboxRelayJob, "enabled", false);
    }

    @Test
    void shouldDispatchPendingCallbackAndMarkSent() throws Exception {
        String taskId = "tsk_relay_001";
        String sinkUrl = IntegrationTestStack.mockLlmBaseUrl() + "/mock/webhook-sink";
        insertOutboxFixture("evt_relay_001", taskId, sinkUrl, "NEW", 0, -60);

        outboxRelayJob.relayPendingEvents();

        // 真实 HTTP 派发成功 → 消息表标记 SENT
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_event WHERE event_id = 'evt_relay_001'", String.class);
        assertThat(status).isEqualTo("SENT");

        // 真实 Webhook 接收器收到了回调体
        List<Map<String, Object>> sink = IntegrationTestStack.webhookSinkRecords();
        assertThat(sink).anySatisfy(record -> {
            Map<String, Object> payload = (Map<String, Object>) record.get("payload");
            assertThat(payload.get("taskId")).isEqualTo(taskId);
        });
    }

    @Test
    void shouldNotPickUpEventsNotYetDue() {
        insertOutboxFixture("evt_relay_002", "tsk_relay_002",
                IntegrationTestStack.mockLlmBaseUrl() + "/mock/webhook-sink", "NEW", 0, 3600);

        outboxRelayJob.relayPendingEvents();

        // next_retry_time 在未来的事件不允许被扫描出来
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count FROM outbox_event WHERE event_id = 'evt_relay_002'");
        assertThat(row.get("status")).isEqualTo("NEW");
        assertThat(((Number) row.get("retry_count")).intValue()).isZero();
    }

    @Test
    void shouldMarkRetryWithBackoffWhenWebhookEndpointDown() {
        insertOutboxFixture("evt_relay_003", "tsk_relay_003", DEAD_ENDPOINT, "NEW", 0, -60);

        outboxRelayJob.relayPendingEvents();

        // 真实连接失败(目标端口拒绝连接) → 退避重投：状态保持 NEW，retry_count+1，next_retry_time 顺延到未来
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, next_retry_time FROM outbox_event WHERE event_id = 'evt_relay_003'");
        assertThat(row.get("status")).isEqualTo("NEW");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(1);
        assertThat(row.get("next_retry_time")).isNotNull();
    }

    @Test
    void shouldMarkDeadWhenRetriesExhausted() {
        // retry_count=4：下一次失败即达到 MAX_RETRIES=5 → 标记 DEAD，绝不再无声丢失
        insertOutboxFixture("evt_relay_004", "tsk_relay_004", DEAD_ENDPOINT, "NEW", 4, -60);

        outboxRelayJob.relayPendingEvents();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count FROM outbox_event WHERE event_id = 'evt_relay_004'");
        assertThat(row.get("status")).isEqualTo("DEAD");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(5);
    }

    // ---------- 夹具：模拟"待补偿"的真实存量事件行 ----------

    private void insertOutboxFixture(String eventId, String taskId, String callbackUrl,
                                     String status, int retryCount, int dueIn) {
        String payloadJson;
        try {
            payloadJson = MAPPER.writeValueAsString(Map.of(
                    "taskId", taskId,
                    "bizType", "PRODUCT",
                    "bizId", "BIZ_" + UUID.randomUUID().toString().substring(0, 8),
                    "status", "APPROVED",
                    "decisionSource", "LLM",
                    "callbackUrl", callbackUrl));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize outbox fixture payload", e);
        }
        jdbcTemplate.update(
                "INSERT INTO outbox_event (event_id, event_type, aggregate_id, payload_json, status, retry_count, next_retry_time) "
                        + "VALUES (?, 'RESULT_CALLBACK', ?, ?, ?, ?, ?)",
                eventId, taskId, payloadJson, status, retryCount,
                // 到期时间用 Java 侧时钟生成：与扫描逻辑的 LocalDateTime.now() 同源，
                // 避免 MySQL 容器(UTC)与 JVM(本地时区)的 NOW() 偏差
                java.time.LocalDateTime.now().plusSeconds(dueIn));
    }
}
