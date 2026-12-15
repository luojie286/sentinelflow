package com.sentinelflow.domain.service;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.OutboxEvent;
import com.sentinelflow.domain.enums.OutboxEventType;
import com.sentinelflow.domain.enums.OutboxStatus;
import com.sentinelflow.domain.mapper.OutboxEventMapper;
import com.sentinelflow.domain.port.OutboxDispatcher;
import com.sentinelflow.domain.util.TraceContext;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class OutboxService {

    private static final int MAX_RETRIES = 5;

    private final OutboxEventMapper outboxEventMapper;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<OutboxDispatcher> dispatcherProvider;
    private final ExecutorService immediateDispatchPool;

    public OutboxService(OutboxEventMapper outboxEventMapper,
                         ObjectMapper objectMapper,
                         ObjectProvider<OutboxDispatcher> dispatcherProvider) {
        this.outboxEventMapper = outboxEventMapper;
        this.objectMapper = objectMapper;
        this.dispatcherProvider = dispatcherProvider;
        this.immediateDispatchPool = TtlExecutors.getTtlExecutorService(
                Executors.newFixedThreadPool(4, r -> {
                    Thread t = new Thread(r, "outbox-immediate-dispatch");
                    t.setDaemon(true);
                    return t;
                })
        );
    }

    /**
     * Must be called within an active DB transaction.
     * Inserts the outbox row atomically with business state, then schedules non-blocking
     * post-commit dispatch so the DB transaction never holds connections during MQ/HTTP IO.
     */
    public OutboxEvent recordEventAndScheduleDispatch(OutboxEventType eventType,
                                                      String aggregateId,
                                                      Map<String, Object> payload) {
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox payload", e);
        }

        OutboxEvent event = OutboxEvent.builder()
                .eventId(eventId)
                .eventType(eventType.name())
                .aggregateId(aggregateId)
                .payloadJson(payloadJson)
                .status(OutboxStatus.NEW.name())
                .retryCount(0)
                .nextRetryTime(LocalDateTime.now())
                .build();
        outboxEventMapper.insert(event);

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchAsync(event);
                }
            });
        } else {
            dispatchAsync(event);
        }
        return event;
    }

    public void dispatchAsync(OutboxEvent event) {
        immediateDispatchPool.submit(() -> {
            try {
                TraceContext.syncMdcFromTtl();
                dispatchSingle(event);
            } finally {
                TraceContext.clearMdcOnly();
            }
        });
    }

    public boolean dispatchSingle(OutboxEvent event) {
        OutboxDispatcher dispatcher = dispatcherProvider.getIfAvailable();
        if (dispatcher == null) {
            log.warn("No OutboxDispatcher bean available; eventId={} remains NEW for relay", event.getEventId());
            return false;
        }
        try {
            dispatcher.dispatch(event);
            int updated = outboxEventMapper.markSent(event.getEventId());
            if (updated > 0) {
                log.debug("Outbox event dispatched and marked SENT: eventId={}, type={}, aggregateId={}",
                        event.getEventId(), event.getEventType(), event.getAggregateId());
            }
            return true;
        } catch (Exception ex) {
            int nextRetry = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
            if (nextRetry >= MAX_RETRIES) {
                outboxEventMapper.markDead(event.getEventId(), nextRetry);
                log.error("Outbox event marked DEAD after {} retries: eventId={}, type={}, aggregateId={}",
                        nextRetry, event.getEventId(), event.getEventType(), event.getAggregateId(), ex);
            } else {
                long backoffSeconds = Math.min(60, (long) Math.pow(2, nextRetry) * 3L);
                LocalDateTime nextTime = LocalDateTime.now().plusSeconds(backoffSeconds);
                outboxEventMapper.markRetry(event.getEventId(), nextRetry, nextTime);
                log.warn("Outbox event dispatch failed (attempt {}), scheduled retry at {}: eventId={}, reason={}",
                        nextRetry, nextTime, event.getEventId(), ex.getMessage());
            }
            return false;
        }
    }

    @PreDestroy
    public void shutdown() {
        immediateDispatchPool.shutdown();
    }
}
