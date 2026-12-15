package com.sentinelflow.domain.service;

import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Recovers zombie RUNNING tasks whose lease_expire_time has elapsed (e.g., process crash),
 * safely rolling them back to PENDING and re-emitting a TASK_DISPATCH outbox event
 * so checkpointed LiteFlow nodes resume without repeating completed LLM calls.
 */
@Slf4j
@Component
public class LeaseRecoveryJob {

    private static final String LOCK_KEY = "sentinelflow:lock:lease-recovery";

    private final ReviewTaskMapper reviewTaskMapper;
    private final TaskStateMachineService stateMachineService;
    private final ObjectProvider<RedissonClient> redissonProvider;

    @Value("${sentinelflow.jobs.lease-recovery.enabled:true}")
    private boolean enabled;

    @Value("${sentinelflow.task.max-retries:3}")
    private int maxRetries;

    public LeaseRecoveryJob(ReviewTaskMapper reviewTaskMapper,
                            TaskStateMachineService stateMachineService,
                            ObjectProvider<RedissonClient> redissonProvider) {
        this.reviewTaskMapper = reviewTaskMapper;
        this.stateMachineService = stateMachineService;
        this.redissonProvider = redissonProvider;
    }

    @Scheduled(fixedDelayString = "${sentinelflow.jobs.lease-recovery.delay-ms:10000}")
    public void recoverExpiredLeases() {
        if (!enabled) {
            return;
        }
        RedissonClient redisson = redissonProvider.getIfAvailable();
        RLock lock = redisson != null ? redisson.getLock(LOCK_KEY) : null;
        boolean locked = false;
        try {
            if (lock != null) {
                locked = lock.tryLock(0, 20, TimeUnit.SECONDS);
                if (!locked) {
                    return;
                }
            }
            List<ReviewTask> zombies = reviewTaskMapper.findExpiredRunningTasks(LocalDateTime.now(), 50);
            for (ReviewTask zombie : zombies) {
                int nextRetry = (zombie.getRetryCount() == null ? 0 : zombie.getRetryCount()) + 1;
                if (nextRetry > maxRetries) {
                    log.warn("Zombie task exceeded max retries ({}), routing to MANUAL_REVIEW: taskId={}",
                            maxRetries, zombie.getTaskId());
                    stateMachineService.markDlqFallback(
                            zombie.getTaskId(),
                            TaskStatus.MANUAL_REVIEW,
                            "Lease expired repeatedly after " + maxRetries + " attempts; routed to manual review"
                    );
                } else {
                    boolean recovered = stateMachineService.requeueRunningToPending(
                            zombie.getTaskId(),
                            zombie.getVersion(),
                            nextRetry,
                            "Lease expired at " + zombie.getLeaseExpireTime() + "; recovered for checkpoint resume",
                            true
                    );
                    if (recovered) {
                        log.info("Recovered zombie task back to PENDING: taskId={}, nextRetry={}",
                                zombie.getTaskId(), nextRetry);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("LeaseRecoveryJob execution error", e);
        } finally {
            if (locked && lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
