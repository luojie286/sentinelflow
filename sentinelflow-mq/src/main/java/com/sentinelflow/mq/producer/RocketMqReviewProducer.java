package com.sentinelflow.mq.producer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.mq.config.MqProperties;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sentinelflow.mq.mode", havingValue = "rocketmq", matchIfMissing = true)
public class RocketMqReviewProducer implements ReviewMqProducer {

    private final MqProperties properties;
    private final ObjectMapper objectMapper;
    private DefaultMQProducer producer;

    @PostConstruct
    public void start() throws Exception {
        this.producer = new DefaultMQProducer(properties.getProducerGroup());
        this.producer.setNamesrvAddr(properties.getNamesrvAddr());
        this.producer.setSendMsgTimeout(5000);
        this.producer.setRetryTimesWhenSendFailed(2);
        this.producer.start();
        log.info("RocketMQ producer started: group={}, namesrv={}",
                properties.getProducerGroup(), properties.getNamesrvAddr());
    }

    @PreDestroy
    public void shutdown() {
        if (this.producer != null) {
            this.producer.shutdown();
            log.info("RocketMQ producer shut down");
        }
    }

    @Override
    public void sendTask(ReviewTaskMessage message) throws Exception {
        String topic = "SLOW_RETRY".equalsIgnoreCase(message.getQueue())
                ? properties.getSlowRetryTopic()
                : properties.getFastTopic();
        String tag = message.getBizType() == null ? "DEFAULT" : message.getBizType();
        byte[] body = objectMapper.writeValueAsBytes(message);
        Message mqMsg = new Message(topic, tag, message.getTaskId(), body);
        SendResult result = producer.send(mqMsg);
        log.debug("Sent MQ task message: topic={}, taskId={}, msgId={}, status={}",
                topic, message.getTaskId(), result.getMsgId(), result.getSendStatus());
    }

    @Override
    public void sendDelayedRetry(ReviewTaskMessage message, int attempt) throws Exception {
        List<Integer> levels = properties.getDelayLevels();
        int idx = Math.min(Math.max(0, attempt - 1), levels.size() - 1);
        int delayLevel = levels.get(idx);

        message.setQueue("SLOW_RETRY");
        message.setRetryAttempt(attempt);
        byte[] body = objectMapper.writeValueAsBytes(message);
        Message mqMsg = new Message(
                properties.getSlowRetryTopic(),
                "RETRY",
                message.getTaskId(),
                body
        );
        mqMsg.setDelayTimeLevel(delayLevel);
        SendResult result = producer.send(mqMsg);
        log.info("Scheduled RocketMQ delayed retry: topic={}, taskId={}, attempt={}, delayLevel={}, msgId={}",
                properties.getSlowRetryTopic(), message.getTaskId(), attempt, delayLevel, result.getMsgId());
    }

    @Override
    public void sendToDlq(ReviewTaskMessage message) throws Exception {
        byte[] body = objectMapper.writeValueAsBytes(message);
        Message mqMsg = new Message(
                properties.getDlqTopic(),
                "DLQ",
                message.getTaskId(),
                body
        );
        SendResult result = producer.send(mqMsg);
        log.warn("Routed task message to DLQ: topic={}, taskId={}, msgId={}",
                properties.getDlqTopic(), message.getTaskId(), result.getMsgId());
    }
}
