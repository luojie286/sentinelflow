package com.sentinelflow.domain.service;

import com.sentinelflow.domain.entity.OutboxEvent;
import com.sentinelflow.domain.mapper.OutboxEventMapper;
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
 * Periodically scans outbox_event for NEW rows whose next_retry_time <= NOW(),
 * guarded by a Redisson distributed lock to avoid duplicate polling across instances.
 */
@Slf4j
@Component
public class OutboxRelayJob {

    private static final String LOCK_KEY = "sentinelflow:lock:outbox-relay";

    private final OutboxEventMapper outboxEventMapper;
    private final OutboxService outboxService;
    private final ObjectProvider<RedissonClient> redissonProvider;

    @Value("${sentinelflow.jobs.outbox-relay.enabled:true}")
    private boolean enabled;

    public OutboxRelayJob(OutboxEventMapper outboxEventMapper,
                          OutboxService outboxService,
                          ObjectProvider<RedissonClient> redissonProvider) {
        this.outboxEventMapper = outboxEventMapper;
        this.outboxService = outboxService;
        this.redissonProvider = redissonProvider;
    }

    @Scheduled(fixedDelayString = "${sentinelflow.jobs.outbox-relay.delay-ms:3000}")
    public void relayPendingEvents() {
        if (!enabled) {
            return;
        }
        RedissonClient redisson = redissonProvider.getIfAvailable();
        RLock lock = redisson != null ? redisson.getLock(LOCK_KEY) : null;
        boolean locked = false;
        try {
            if (lock != null) {
                locked = lock.tryLock(0, 15, TimeUnit.SECONDS);
                if (!locked) {
                    return;
                }
            }
            List<OutboxEvent> events = outboxEventMapper.findPendingEvents(LocalDateTime.now(), 50);
            if (!events.isEmpty()) {
                log.debug("OutboxRelayJob picked up {} pending events", events.size());
            }
            for (OutboxEvent event : events) {
                outboxService.dispatchSingle(event);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("OutboxRelayJob execution error", e);
        } finally {
            if (locked && lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
