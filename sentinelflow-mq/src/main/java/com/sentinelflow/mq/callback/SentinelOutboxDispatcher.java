package com.sentinelflow.mq.callback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.OutboxEvent;
import com.sentinelflow.domain.enums.OutboxEventType;
import com.sentinelflow.domain.port.OutboxDispatcher;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import com.sentinelflow.mq.producer.ReviewMqProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Bridges Transactional Outbox events to RocketMQ (TASK_DISPATCH) and upstream Webhooks (RESULT_CALLBACK).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SentinelOutboxDispatcher implements OutboxDispatcher {

    private final ReviewMqProducer mqProducer;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Override
    public void dispatch(OutboxEvent event) throws Exception {
        OutboxEventType type = OutboxEventType.valueOf(event.getEventType());
        if (type == OutboxEventType.TASK_DISPATCH) {
            ReviewTaskMessage msg = objectMapper.readValue(event.getPayloadJson(), ReviewTaskMessage.class);
            mqProducer.sendTask(msg);
        } else if (type == OutboxEventType.RESULT_CALLBACK) {
            dispatchWebhook(event);
        } else {
            throw new IllegalArgumentException("Unsupported outbox event type: " + event.getEventType());
        }
    }

    private void dispatchWebhook(OutboxEvent event) throws Exception {
        JsonNode root = objectMapper.readTree(event.getPayloadJson());
        String callbackUrl = root.path("callbackUrl").asText("");
        if (callbackUrl.isBlank()) {
            log.debug("No callbackUrl present on RESULT_CALLBACK eventId={}, marking sent", event.getEventId());
            return;
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(callbackUrl))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-Idempotency-Key", event.getEventId())
                .header("X-SentinelFlow-Task-Id", event.getAggregateId())
                .POST(HttpRequest.BodyPublishers.ofString(event.getPayloadJson()))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        int code = response.statusCode();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("Webhook callback failed with HTTP " + code + " to " + callbackUrl);
        }
        log.info("Webhook callback delivered: taskId={}, url={}, status={}",
                event.getAggregateId(), callbackUrl, code);
    }
}
