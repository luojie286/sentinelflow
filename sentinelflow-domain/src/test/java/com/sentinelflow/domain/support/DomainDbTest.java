package com.sentinelflow.domain.support;

import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.service.ReviewIngestionService;
import com.sentinelflow.domain.testsupport.DomainTestApplication;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.Map;

/**
 * domain 层真实数据库测试基类：
 * 数据源指向 {@link RealMySql} 真实 MySQL 8.0 容器，测试间清空全部业务表。
 */
@SpringBootTest(classes = DomainTestApplication.class)
public abstract class DomainDbTest {

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ReviewIngestionService ingestionService;

    @DynamicPropertySource
    static void realMySqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", RealMySql::jdbcUrl);
        registry.add("spring.datasource.username", RealMySql::username);
        registry.add("spring.datasource.password", RealMySql::password);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    @BeforeEach
    void cleanRealDatabase() {
        jdbcTemplate.update("DELETE FROM outbox_event");
        jdbcTemplate.update("DELETE FROM node_execution_log");
        jdbcTemplate.update("DELETE FROM llm_audit_log");
        jdbcTemplate.update("DELETE FROM review_task");
    }

    /** 走真实摄入链路创建一个 PENDING 任务，避免测试直接拼造任务行 */
    protected String createPendingTask(String bizId, String content) {
        ReviewPayload payload = ReviewPayload.builder()
                .bizType("PRODUCT")
                .bizId(bizId)
                .content(content)
                .category("FURNITURE")
                .merchantId("M_TEST_1")
                .build();
        return ingestionService.submitReview(payload).getTask().getTaskId();
    }

    protected String statusOf(String taskId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM review_task WHERE task_id = ?", String.class, taskId);
    }

    protected int versionOf(String taskId) {
        return jdbcTemplate.queryForObject(
                "SELECT version FROM review_task WHERE task_id = ?", Integer.class, taskId);
    }

    protected Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "SELECT status, decision_source, risk_score, reason, retry_count, version FROM review_task WHERE task_id = ?",
                taskId);
    }

    protected static boolean riskScoreEquals(Object dbValue, String expected) {
        return new BigDecimal(String.valueOf(dbValue)).compareTo(new BigDecimal(expected)) == 0;
    }
}
