package com.sentinelflow.domain.service;

import com.sentinelflow.domain.support.DomainDbTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 僵尸任务租约巡检(LeaseRecoveryJob)的真实数据库语义测试：
 * 模拟"执行机器宕机留下过期 RUNNING 任务"，验证恢复与兜底路由。
 */
class LeaseRecoveryDbTest extends DomainDbTest {

    @Autowired
    private TaskStateMachineService stateMachineService;

    @Autowired
    private LeaseRecoveryJob leaseRecoveryJob;

    /** 领取任务并把租约设置为已过期(负租约 = 执行方"宕机") */
    private String claimWithExpiredLease(String bizId, int retryCount) {
        String taskId = createPendingTask(bizId, "手工编织藤椅");
        assertThat(stateMachineService.tryClaimForExecution(taskId, -10)).isPresent();
        if (retryCount > 0) {
            jdbcTemplate.update("UPDATE review_task SET retry_count = ? WHERE task_id = ?", retryCount, taskId);
        }
        return taskId;
    }

    @Test
    void shouldRequeueExpiredRunningTaskAndReemitDispatchEvent() {
        String taskId = claimWithExpiredLease("BIZ_LEASE_001", 0);

        leaseRecoveryJob.recoverExpiredLeases();

        Map<String, Object> row = rowOf(taskId);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(1);

        // 恢复的同时必须重新生成 TASK_DISPATCH 事件(SLOW_RETRY 队列)，断点续跑才有触发源
        Integer dispatch = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? "
                        + "AND event_type = 'TASK_DISPATCH' AND payload_json LIKE '%SLOW_RETRY%'",
                Integer.class, taskId);
        assertThat(dispatch).isEqualTo(1);
    }

    @Test
    void shouldRouteRepeatedlyExpiredTaskToManualReview() {
        // retry_count 已达 max-retries=3，再过期一次必须进人工兜底而不是继续自动重试
        String taskId = claimWithExpiredLease("BIZ_LEASE_002", 3);

        leaseRecoveryJob.recoverExpiredLeases();

        assertThat(statusOf(taskId)).isEqualTo("MANUAL_REVIEW");
    }

    @Test
    void shouldNotTouchHealthyRunningTaskWithUnexpiredLease() {
        String taskId = createPendingTask("BIZ_LEASE_003", "实木折叠餐桌");
        assertThat(stateMachineService.tryClaimForExecution(taskId, 600)).isPresent();

        leaseRecoveryJob.recoverExpiredLeases();

        // 租约未过期的任务巡检必须完全不打扰
        assertThat(statusOf(taskId)).isEqualTo("RUNNING");
        Map<String, Object> row = rowOf(taskId);
        assertThat(((Number) row.get("retry_count")).intValue()).isZero();
    }
}
