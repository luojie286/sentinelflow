package com.sentinelflow.domain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.model.SubmitReviewResult;
import com.sentinelflow.domain.support.DomainDbTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 摄入幂等与本地消息表(Outbox)落库语义 —— 全部断言直接查真实 MySQL 业务表。
 */
class ReviewIngestionTest extends DomainDbTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ReviewPayload payload(String bizId, String content) {
        return ReviewPayload.builder()
                .bizType("PRODUCT")
                .bizId(bizId)
                .content(content)
                .category("ELECTRONICS")
                .merchantId("M_TEST_1")
                .build();
    }

    @Test
    void shouldCreateExactlyOneTaskForDuplicateBizKeyAndReturnSameTaskId() {
        SubmitReviewResult first = ingestionService.submitReview(payload("BIZ_IDEM_001", "旗舰无线耳机 正品联保"));
        assertThat(first.isIdempotentHit()).isFalse();
        assertThat(first.getTask().getTaskId()).startsWith("tsk_");

        SubmitReviewResult second = ingestionService.submitReview(payload("BIZ_IDEM_001", "旗舰无线耳机 正品联保"));
        assertThat(second.isIdempotentHit()).isTrue();
        assertThat(second.getTask().getTaskId()).isEqualTo(first.getTask().getTaskId());

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM review_task WHERE biz_type = 'PRODUCT' AND biz_id = 'BIZ_IDEM_001'",
                Integer.class);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void shouldPersistNewTaskInPendingStateWithCleanInitialFields() {
        SubmitReviewResult result = ingestionService.submitReview(payload("BIZ_INIT_001", "手工编织实木小茶几"));

        Map<String, Object> row = rowOf(result.getTask().getTaskId());
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("decision_source")).isNull();
        assertThat(row.get("risk_score")).isNull();
        assertThat(((Number) row.get("retry_count")).intValue()).isZero();
        assertThat(((Number) row.get("version")).intValue()).isZero();
    }

    @Test
    void shouldRecordTaskDispatchOutboxEventInSameTransaction() {
        SubmitReviewResult result = ingestionService.submitReview(payload("BIZ_OUTBOX_001", "短内容商品描述"));

        List<Map<String, Object>> events = jdbcTemplate.queryForList(
                "SELECT event_type, aggregate_id, status, payload_json FROM outbox_event WHERE aggregate_id = ?",
                result.getTask().getTaskId());
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("event_type")).isEqualTo("TASK_DISPATCH");
        assertThat(events.get(0).get("aggregate_id")).isEqualTo(result.getTask().getTaskId());
        // 消息表初始状态 NEW，等待派发；同事务写入保证不丢事件
        assertThat(events.get(0).get("status")).isEqualTo("NEW");
        assertThat(queueOf((String) events.get(0).get("payload_json"))).isEqualTo("FAST");
    }

    @Test
    void shouldRouteOverLengthContentToSlowRetryQueue() {
        String longContent = "这是一段超过五百字的超长商品描述文本，用于触发慢队列路由".repeat(30);
        SubmitReviewResult result = ingestionService.submitReview(payload("BIZ_SLOW_001", longContent));

        String payloadJson = jdbcTemplate.queryForObject(
                "SELECT payload_json FROM outbox_event WHERE aggregate_id = ?",
                String.class, result.getTask().getTaskId());
        assertThat(queueOf(payloadJson)).isEqualTo("SLOW_RETRY");
    }

    private String queueOf(String payloadJson) {
        try {
            JsonNode payload = MAPPER.readTree(payloadJson);
            return payload.get("queue").asText();
        } catch (Exception e) {
            throw new IllegalStateException("payload_json 不是合法 JSON: " + payloadJson, e);
        }
    }
}
