package com.sentinelflow.domain.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.NodeExecutionLog;
import com.sentinelflow.domain.enums.NodeStatus;
import com.sentinelflow.domain.mapper.NodeExecutionLogMapper;
import com.sentinelflow.domain.model.TaskSseEvent;
import com.sentinelflow.domain.port.TaskEventPublisher;
import com.sentinelflow.domain.util.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class NodeSnapshotService {

    private final NodeExecutionLogMapper nodeExecutionLogMapper;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<TaskEventPublisher> eventPublisherProvider;

    public NodeSnapshotService(NodeExecutionLogMapper nodeExecutionLogMapper,
                               ObjectMapper objectMapper,
                               ObjectProvider<TaskEventPublisher> eventPublisherProvider) {
        this.nodeExecutionLogMapper = nodeExecutionLogMapper;
        this.objectMapper = objectMapper;
        this.eventPublisherProvider = eventPublisherProvider;
    }

    public NodeExecutionLog findSnapshot(String taskId, String nodeId) {
        return nodeExecutionLogMapper.findByTaskIdAndNodeId(taskId, nodeId);
    }

    public List<NodeExecutionLog> findAllByTaskId(String taskId) {
        return nodeExecutionLogMapper.findByTaskIdOrderByIdAsc(taskId);
    }

    public void saveSnapshot(String taskId,
                             String nodeId,
                             NodeStatus status,
                             Object input,
                             Object output,
                             int costMs,
                             String errorMsg) {
        String inputJson = toJsonSafe(input);
        String outputJson = toJsonSafe(output);
        String truncatedErr = errorMsg != null && errorMsg.length() > 500 ? errorMsg.substring(0, 500) : errorMsg;
        String traceId = TraceContext.get();

        NodeExecutionLog existing = nodeExecutionLogMapper.findByTaskIdAndNodeId(taskId, nodeId);
        if (existing != null) {
            nodeExecutionLogMapper.updateByTaskIdAndNodeId(
                    taskId, nodeId, status.name(), inputJson, outputJson, costMs, truncatedErr, traceId);
        } else {
            NodeExecutionLog record = NodeExecutionLog.builder()
                    .taskId(taskId)
                    .nodeId(nodeId)
                    .nodeStatus(status.name())
                    .inputJson(inputJson)
                    .outputJson(outputJson)
                    .costMs(costMs)
                    .errorMsg(truncatedErr)
                    .traceId(traceId)
                    .build();
            try {
                nodeExecutionLogMapper.insert(record);
            } catch (DuplicateKeyException ex) {
                nodeExecutionLogMapper.updateByTaskIdAndNodeId(
                        taskId, nodeId, status.name(), inputJson, outputJson, costMs, truncatedErr, traceId);
            }
        }

        TaskEventPublisher publisher = eventPublisherProvider.getIfAvailable();
        if (publisher != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> dataMap = output instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : (output == null ? null : Map.of("output", output));
            publisher.publish(TaskSseEvent.builder()
                    .taskId(taskId)
                    .eventType("NODE_COMPLETED")
                    .nodeId(nodeId)
                    .nodeStatus(status.name())
                    .costMs(costMs)
                    .reason(truncatedErr)
                    .data(dataMap)
                    .traceId(traceId)
                    .build());
        }
    }

    private String toJsonSafe(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof String s) {
            return s;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize node snapshot object: {}", e.getMessage());
            return "{\"serializationError\":true}";
        }
    }
}
