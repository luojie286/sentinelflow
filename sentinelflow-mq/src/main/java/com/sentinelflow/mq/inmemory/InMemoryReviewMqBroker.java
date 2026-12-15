package com.sentinelflow.mq.inmemory;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.sentinelflow.mq.config.MqProperties;
import com.sentinelflow.mq.consumer.ReviewTaskConsumerHandler;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import com.sentinelflow.mq.producer.ReviewMqProducer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight in-memory MQ broker used exclusively when sentinelflow.mq.mode=in-memory
 * (e.g., fast H2/Mockito integration tests). Preserves fast/slow isolation, delayed retry, and DLQ semantics.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sentinelflow.mq.mode", havingValue = "in-memory")
public class InMemoryReviewMqBroker implements ReviewMqProducer {

    private final MqProperties properties;
    private final ObjectProvider<ReviewTaskConsumerHandler> handlerProvider;
    private final ExecutorService fastPool = TtlExecutors.getTtlExecutorService(Executors.newFixedThreadPool(4));
    private final ScheduledExecutorService slowDelayPool = Executors.newScheduledThreadPool(2);

    public InMemoryReviewMqBroker(MqProperties properties,
                                  ObjectProvider<ReviewTaskConsumerHandler> handlerProvider) {
        this.properties = properties;
        this.handlerProvider = handlerProvider;
        log.info("Initialized InMemoryReviewMqBroker (sentinelflow.mq.mode=in-memory)");
    }

    @Override
    public void sendTask(ReviewTaskMessage message) {
        String topic = "SLOW_RETRY".equalsIgnoreCase(message.getQueue())
                ? properties.getSlowRetryTopic()
                : properties.getFastTopic();
        ExecutorService pool = "SLOW_RETRY".equalsIgnoreCase(message.getQueue()) ? slowDelayPool : fastPool;
        pool.submit(() -> handlerProvider.getObject().handleReviewMessage(message, topic));
    }

    @Override
    public void sendDelayedRetry(ReviewTaskMessage message, int attempt) {
        List<Long> delays = properties.getInMemoryDelayMs();
        int idx = Math.min(Math.max(0, attempt - 1), delays.size() - 1);
        long delayMs = delays.get(idx);
        message.setQueue("SLOW_RETRY");
        message.setRetryAttempt(attempt);
        slowDelayPool.schedule(
                () -> handlerProvider.getObject().handleReviewMessage(message, properties.getSlowRetryTopic()),
                delayMs,
                TimeUnit.MILLISECONDS
        );
    }

    @Override
    public void sendToDlq(ReviewTaskMessage message) {
        slowDelayPool.submit(() -> handlerProvider.getObject().handleDlqMessage(message));
    }

    @PreDestroy
    public void shutdown() {
        fastPool.shutdown();
        slowDelayPool.shutdown();
    }
}
