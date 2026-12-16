package com.sentinelflow.domain.service;

import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.exception.IllegalStateTransitionException;
import com.sentinelflow.domain.exception.OptimisticLockConflictException;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.model.SubmitReviewResult;
import com.sentinelflow.domain.support.DomainDbTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实并发竞争语义测试 —— 幂等摄入与人工裁决是两个"多写者抢一行"的核心承诺：
 * <p>
 * 1. 同一 (bizType, bizId) 被并发重复提交时，唯一键 uk_biz_idempotent 必须保证
 *    只产生一个任务、一条 TASK_DISPATCH 事件，所有调用方拿到同一个 taskId；<br>
 * 2. 同一 MANUAL_REVIEW 任务被并发抢审时，乐观锁 CAS 必须保证只有一个赢家，
 *    且 RESULT_CALLBACK 事件只写一条。
 * <p>
 * 用真实线程 + 真实 MySQL 行锁/唯一键/乐观锁验证，无任何测试桩。
 */
class ConcurrencyRaceTest extends DomainDbTest {

    private static final int RACERS = 8;

    @Autowired
    private TaskStateMachineService stateMachineService;

    // ---------- 并发重复提交：唯一键竞争必须收敛到单一任务 ----------

    @Test
    void shouldResolveConcurrentDuplicateBizKeySubmissionToExactlyOneTask() throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        try {
            List<Future<SubmitReviewResult>> futures = new ArrayList<>();
            for (int i = 0; i < RACERS; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return ingestionService.submitReview(payload("BIZ_RACE_001"));
                }));
            }
            startGate.countDown();

            List<SubmitReviewResult> results = new ArrayList<>();
            for (Future<SubmitReviewResult> future : futures) {
                // 任何一方抛出异常(含 DuplicateKeyException 外泄)都会在此暴露
                results.add(future.get(30, TimeUnit.SECONDS));
            }

            // 所有并发调用方必须收敛到同一个 taskId
            String taskId = results.get(0).getTask().getTaskId();
            assertThat(results).allSatisfy(r ->
                    assertThat(r.getTask().getTaskId()).isEqualTo(taskId));

            // 恰好一个赢家(真实插入)，其余全部命中幂等
            assertThat(results.stream().filter(r -> !r.isIdempotentHit())).hasSize(1);
            assertThat(results.stream().filter(SubmitReviewResult::isIdempotentHit)).hasSize(RACERS - 1);

            // 数据库侧收敛：唯一任务行 + 唯一 TASK_DISPATCH 事件(绝不重复派发)
            Integer taskRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM review_task WHERE biz_type = 'PRODUCT' AND biz_id = 'BIZ_RACE_001'",
                    Integer.class);
            assertThat(taskRows).isEqualTo(1);
            Integer dispatchEvents = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = 'TASK_DISPATCH'",
                    Integer.class, taskId);
            assertThat(dispatchEvents).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- 并发抢审：乐观锁必须只允许一个赢家 ----------

    @Test
    void shouldAllowExactlyOneManualDecisionWinnerUnderConcurrentRace() throws Exception {
        String taskId = createPendingTask("BIZ_RACE_002", "温和草本润喉糖");
        jdbcTemplate.update("UPDATE review_task SET callback_url = ? WHERE task_id = ?",
                "http://127.0.0.1:1/webhook", taskId);
        assertThat(stateMachineService.tryClaimForExecution(taskId, 60)).isPresent();
        stateMachineService.completeFromRunning(taskId, versionOf(taskId), TaskStatus.MANUAL_REVIEW,
                DecisionSource.RULE, null, "医疗类目红线进入人工复核");
        int manualVersion = versionOf(taskId);

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        try {
            List<Future<ReviewTaskResult>> futures = new ArrayList<>();
            for (int i = 0; i < RACERS; i++) {
                String reviewer = "rev-" + i;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    try {
                        var updated = stateMachineService.applyManualDecision(
                                taskId, manualVersion, TaskStatus.APPROVED, "并发抢审", reviewer);
                        return new ReviewTaskResult(true, updated.getReason(), null);
                    } catch (RuntimeException e) {
                        return new ReviewTaskResult(false, null, e);
                    }
                }));
            }
            startGate.countDown();

            int winners = 0;
            String winnerReason = null;
            for (Future<ReviewTaskResult> future : futures) {
                ReviewTaskResult result = future.get(30, TimeUnit.SECONDS);
                if (result.won()) {
                    winners++;
                    winnerReason = result.reason();
                } else {
                    // 落败者只能以两种受控方式失败：版本冲突(抢到同一版本)或状态迁移非法(读到赢家已推进的终态)
                    assertThat(result.error())
                            .isInstanceOfAny(OptimisticLockConflictException.class,
                                    IllegalStateTransitionException.class);
                }
            }

            // 乐观锁契约：恰好一个赢家，其余全部受控落败
            assertThat(winners).isEqualTo(1);
            assertThat(winnerReason).startsWith("[Manual:rev-");

            // 终态由唯一赢家决定，且 RESULT_CALLBACK 只写一条(绝不重复回调)
            Map<String, Object> row = rowOf(taskId);
            assertThat(row.get("status")).isEqualTo("APPROVED");
            assertThat(row.get("decision_source")).isEqualTo("MANUAL");
            Integer callbacks = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = 'RESULT_CALLBACK'",
                    Integer.class, taskId);
            assertThat(callbacks).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private ReviewPayload payload(String bizId) {
        return ReviewPayload.builder()
                .bizType("PRODUCT")
                .bizId(bizId)
                .content("旗舰无线耳机 正品联保")
                .category("ELECTRONICS")
                .merchantId("M_RACE")
                .build();
    }

    private record ReviewTaskResult(boolean won, String reason, RuntimeException error) {
    }
}
