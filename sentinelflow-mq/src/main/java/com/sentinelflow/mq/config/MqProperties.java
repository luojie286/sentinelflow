package com.sentinelflow.mq.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "sentinelflow.mq")
public class MqProperties {
    /**
     * rocketmq | in-memory
     */
    private String mode = "rocketmq";
    private String namesrvAddr = "127.0.0.1:9876";
    private String producerGroup = "sentinelflow-producer-group";
    private String fastTopic = "REVIEW_FAST";
    private String slowRetryTopic = "REVIEW_SLOW_RETRY";
    private String dlqTopic = "REVIEW_DLQ";
    private String fastConsumerGroup = "sentinelflow-fast-consumer";
    private String slowConsumerGroup = "sentinelflow-slow-consumer";
    private String dlqConsumerGroup = "sentinelflow-dlq-consumer";
    private int maxRetries = 3;
    /**
     * RocketMQ built-in delay levels: 1=1s, 2=5s, 3=10s, 4=30s, 5=1m, 6=2m.
     * Default: 10s -> 30s -> 2m (levels 3, 4, 6).
     */
    private List<Integer> delayLevels = List.of(3, 4, 6);
    /**
     * Used only in in-memory mode (milliseconds).
     */
    private List<Long> inMemoryDelayMs = List.of(500L, 1000L, 2000L);
}
