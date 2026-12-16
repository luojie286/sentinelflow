package com.sentinelflow.domain.service;

import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.exception.IllegalStateTransitionException;
import com.sentinelflow.domain.exception.OptimisticLockConflictException;
import com.sentinelflow.domain.support.DomainDbTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * FSM 状态机 + 乐观锁 CAS 的真实数据库语义测试。
 * 期望值均来自 DESIGN.md 定义的状态机契约，而非照抄程序输出。
 */
class TaskStateMachineDbTest extends DomainDbTest {

    @Autowired
    private TaskStateMachineService stateMachineService;

    @Test
    void shouldClaimPendingTaskExactlyOnceAndSetLease() {
        String taskId = createPendingTask("BIZ_CLAIM_001", "北欧简约实木书架");

        var claimed = stateMachineService.tryClaimForExecution(taskId, 60);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().getStatus()).isEqualTo("RUNNING");
        assertThat(claimed.get().getLeaseExpireTime()).isAfter(LocalDateTime.now());

        // 同一任务不能被二次领取：状态门槛拦截
        assertThat(stateMachineService.tryClaimForExecution(taskId, 60)).isEmpty();
        assertThat(statusOf(taskId)).isEqualTo("RUNNING");
    }

    @Test
    void shouldRejectCompletionWithStaleVersionAndPersistDecisionOnFreshVersion() {
        String taskId = createPendingTask("BIZ_CAS_001", "高仿A货奢侈品手提包");
        stateMachineService.tryClaimForExecution(taskId, 60);
        int version = versionOf(taskId);

        // 过期版本号的完成请求必须失败(乐观锁)，任务保持 RUNNING
        boolean stale = stateMachineService.completeFromRunning(
                taskId, version + 99, TaskStatus.REJECTED, DecisionSource.RULE,
                new BigDecimal("0.9000"), "过期版本请求");
        assertThat(stale).isFalse();
        assertThat(statusOf(taskId)).isEqualTo("RUNNING");

        // 正确版本号推进终态，决策字段全部落库
        boolean done = stateMachineService.completeFromRunning(
                taskId, version, TaskStatus.REJECTED, DecisionSource.RULE,
                new BigDecimal("0.9000"), "命中硬黑名单");
        assertThat(done).isTrue();

        Map<String, Object> row = rowOf(taskId);
        assertThat(row.get("status")).isEqualTo("REJECTED");
        assertThat(row.get("decision_source")).isEqualTo("RULE");
        assertThat(riskScoreEquals(row.get("risk_score"), "0.9")).isTrue();
        assertThat(row.get("reason")).isEqualTo("命中硬黑名单");
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(version + 1);
    }

    @Test
    void shouldNeverLeaveTerminalState() {
        String taskId = createPendingTask("BIZ_TERM_001", "纯棉透气运动T恤");
        stateMachineService.tryClaimForExecution(taskId, 60);
        stateMachineService.completeFromRunning(taskId, versionOf(taskId), TaskStatus.APPROVED,
                DecisionSource.LLM, new BigDecimal("0.1000"), "无违规");

        // 终态后的任何推进都必须失败，数据保持不变
        boolean advanced = stateMachineService.completeFromRunning(taskId, versionOf(taskId),
                TaskStatus.REJECTED, DecisionSource.RULE, new BigDecimal("0.9000"), "终态后改判");
        assertThat(advanced).isFalse();
        assertThat(statusOf(taskId)).isEqualTo("APPROVED");
    }

    @Test
    void shouldApplyManualDecisionWithOptimisticLockAndWriteCallbackOutbox() {
        String taskId = createPendingTask("BIZ_MANUAL_001", "温和草本润喉糖");
        // 真实业务里回调地址由上游传入；这里落库后走真实裁决链路验证 RESULT_CALLBACK 消息表
        jdbcTemplate.update("UPDATE review_task SET callback_url = ? WHERE task_id = ?",
                "http://127.0.0.1:1/webhook", taskId);
        stateMachineService.tryClaimForExecution(taskId, 60);
        stateMachineService.completeFromRunning(taskId, versionOf(taskId), TaskStatus.MANUAL_REVIEW,
                DecisionSource.RULE, new BigDecimal("0.6500"), "医疗类目红线进入人工复核");
        int manualVersion = versionOf(taskId);

        // 旧版本裁决 → 乐观锁冲突
        assertThatThrownBy(() -> stateMachineService.applyManualDecision(
                taskId, manualVersion - 1, TaskStatus.APPROVED, "过期版本", "rev-A"))
                .isInstanceOf(OptimisticLockConflictException.class);

        // 非法目标状态(RUNNING) → FSM 直接拒绝，连 CAS 都不执行
        assertThatThrownBy(() -> stateMachineService.applyManualDecision(
                taskId, manualVersion, TaskStatus.RUNNING, "非法迁移", "rev-A"))
                .isInstanceOf(IllegalStateTransitionException.class);

        // 正确版本裁决成功，审稿人与理由按契约写入
        var updated = stateMachineService.applyManualDecision(
                taskId, manualVersion, TaskStatus.APPROVED, "已核验医疗器械经营资质", "rev-B");
        assertThat(updated.getStatus()).isEqualTo("APPROVED");
        assertThat(updated.getDecisionSource()).isEqualTo("MANUAL");
        assertThat(updated.getReason()).isEqualTo("[Manual:rev-B] 已核验医疗器械经营资质");

        // 终态后重复裁决 → 非法状态迁移
        assertThatThrownBy(() -> stateMachineService.applyManualDecision(
                taskId, versionOf(taskId), TaskStatus.REJECTED, "重复裁决", "rev-C"))
                .isInstanceOf(IllegalStateTransitionException.class);

        // 真实数据库核对：终态 + 消息表生成 RESULT_CALLBACK 事件
        Map<String, Object> row = rowOf(taskId);
        assertThat(row.get("status")).isEqualTo("APPROVED");
        List<Map<String, Object>> callbacks = jdbcTemplate.queryForList(
                "SELECT event_type FROM outbox_event WHERE aggregate_id = ? AND event_type = 'RESULT_CALLBACK'",
                taskId);
        assertThat(callbacks).hasSize(1);
    }

    @Test
    void shouldEnforceFsmTransitionMatrixContract() {
        // PENDING 只允许进入执行态
        assertThat(stateMachineService.canTransition(TaskStatus.PENDING, TaskStatus.RUNNING)).isTrue();
        assertThat(stateMachineService.canTransition(TaskStatus.PENDING, TaskStatus.APPROVED)).isFalse();
        assertThat(stateMachineService.canTransition(TaskStatus.PENDING, TaskStatus.MANUAL_REVIEW)).isFalse();

        // RUNNING 可进终态 / 人工复核 / 回队重试
        assertThat(stateMachineService.canTransition(TaskStatus.RUNNING, TaskStatus.PENDING)).isTrue();
        assertThat(stateMachineService.canTransition(TaskStatus.RUNNING, TaskStatus.APPROVED)).isTrue();
        assertThat(stateMachineService.canTransition(TaskStatus.RUNNING, TaskStatus.FAILED)).isTrue();

        // 人工复核只能被裁决到两个业务终态
        assertThat(stateMachineService.canTransition(TaskStatus.MANUAL_REVIEW, TaskStatus.APPROVED)).isTrue();
        assertThat(stateMachineService.canTransition(TaskStatus.MANUAL_REVIEW, TaskStatus.REJECTED)).isTrue();
        assertThat(stateMachineService.canTransition(TaskStatus.MANUAL_REVIEW, TaskStatus.RUNNING)).isFalse();
        assertThat(stateMachineService.canTransition(TaskStatus.MANUAL_REVIEW, TaskStatus.PENDING)).isFalse();

        // 所有终态都不可再迁出
        for (TaskStatus terminal : new TaskStatus[]{TaskStatus.APPROVED, TaskStatus.REJECTED, TaskStatus.FAILED}) {
            for (TaskStatus next : TaskStatus.values()) {
                assertThat(stateMachineService.canTransition(terminal, next))
                        .as("%s -> %s 必须禁止", terminal, next)
                        .isFalse();
            }
        }
    }

    @Test
    void shouldFallbackToFailedStateFromPendingViaDlqPath() {
        String taskId = createPendingTask("BIZ_DLQ_001", "投资理财咨询");

        boolean ok = stateMachineService.markDlqFallback(taskId, TaskStatus.FAILED, "超过最大重试次数，DLQ兜底");
        assertThat(ok).isTrue();
        assertThat(statusOf(taskId)).isEqualTo("FAILED");
    }
}
