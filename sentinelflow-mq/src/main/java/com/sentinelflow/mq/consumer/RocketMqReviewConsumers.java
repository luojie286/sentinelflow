package com.sentinelflow.mq.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.mq.config.MqProperties;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Isolated RocketMQ consumers for FAST queue, SLOW_RETRY queue, and DLQ fallback queue.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sentinelflow.mq.mode", havingValue = "rocketmq", matchIfMissing = true)
public class RocketMqReviewConsumers {

    private final MqProperties properties;
    private final ObjectMapper objectMapper;
    private final ReviewTaskConsumerHandler handler;

    private final List<DefaultMQPushConsumer> consumers = new ArrayList<>();

    @PostConstruct
    public void startAll() throws Exception {
        consumers.add(startConsumer(properties.getFastConsumerGroup(), properties.getFastTopic(), 8, 16, false));
        consumers.add(startConsumer(properties.getSlowConsumerGroup(), properties.getSlowRetryTopic(), 4, 8, false));
        consumers.add(startConsumer(properties.getDlqConsumerGroup(), properties.getDlqTopic(), 1, 2, true));
    }

    private DefaultMQPushConsumer startConsumer(String group,
                                                String topic,
                                                int minThreads,
                                                int maxThreads,
                                                boolean isDlq) throws Exception {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(group);
        consumer.setNamesrvAddr(properties.getNamesrvAddr());
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeThreadMin(minThreads);
        consumer.setConsumeThreadMax(maxThreads);
        consumer.subscribe(topic, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> {
            for (MessageExt ext : msgs) {
                try {
                    ReviewTaskMessage msg = objectMapper.readValue(ext.getBody(), ReviewTaskMessage.class);
                    if (isDlq) {
                        handler.handleDlqMessage(msg);
                    } else {
                        handler.handleReviewMessage(msg, topic);
                    }
                } catch (Exception e) {
                    log.error("Failed to deserialize or handle MQ message from topic={}", topic, e);
                }
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        consumer.start();
        log.info("RocketMQ consumer started: group={}, topic={}, threads={}-{}, dlq={}",
                group, topic, minThreads, maxThreads, isDlq);
        return consumer;
    }

    @PreDestroy
    public void shutdownAll() {
        for (DefaultMQPushConsumer consumer : consumers) {
            try {
                consumer.shutdown();
            } catch (Exception e) {
                log.warn("Error shutting down RocketMQ consumer: {}", e.getMessage());
            }
        }
    }
}
