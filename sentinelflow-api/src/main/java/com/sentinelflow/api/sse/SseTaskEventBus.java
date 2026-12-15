package com.sentinelflow.api.sse;

import com.sentinelflow.domain.entity.NodeExecutionLog;
import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import com.sentinelflow.domain.model.TaskSseEvent;
import com.sentinelflow.domain.port.TaskEventPublisher;
import com.sentinelflow.domain.service.NodeSnapshotService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Slf4j
@Component
@RequiredArgsConstructor
public class SseTaskEventBus implements TaskEventPublisher {

    private static final long EMITTER_TIMEOUT_MS = 120_000L;

    private final ReviewTaskMapper reviewTaskMapper;
    private final NodeSnapshotService nodeSnapshotService;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String taskId) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        subscribers.computeIfAbsent(taskId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(taskId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        // Immediately replay existing node snapshots and current task state
        replayCurrentState(taskId, emitter);
        return emitter;
    }

    @Override
    public void publish(TaskSseEvent event) {
        if (event == null || event.getTaskId() == null) {
            return;
        }
        List<SseEmitter> list = subscribers.get(event.getTaskId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event()
                        .name(event.getEventType())
                        .data(event));
            } catch (IOException | IllegalStateException ex) {
                removeEmitter(event.getTaskId(), emitter);
            }
        }
    }

    private void replayCurrentState(String taskId, SseEmitter emitter) {
        try {
            List<NodeExecutionLog> nodes = nodeSnapshotService.findAllByTaskId(taskId);
            for (NodeExecutionLog node : nodes) {
                TaskSseEvent evt = TaskSseEvent.builder()
                        .taskId(taskId)
                        .eventType("NODE_COMPLETED")
                        .nodeId(node.getNodeId())
                        .nodeStatus(node.getNodeStatus())
                        .costMs(node.getCostMs())
                        .reason(node.getErrorMsg())
                        .traceId(node.getTraceId())
                        .data(node.getOutputJson() != null ? Map.of("outputJson", node.getOutputJson()) : null)
                        .build();
                emitter.send(SseEmitter.event().name("NODE_COMPLETED").data(evt));
            }

            ReviewTask task = reviewTaskMapper.findByTaskId(taskId);
            if (task != null) {
                TaskSseEvent statusEvt = TaskSseEvent.builder()
                        .taskId(taskId)
                        .eventType("TASK_SNAPSHOT")
                        .taskStatus(task.getStatus())
                        .decisionSource(task.getDecisionSource())
                        .reason(task.getReason())
                        .data(Map.of(
                                "version", task.getVersion(),
                                "retryCount", task.getRetryCount(),
                                "riskScore", task.getRiskScore() == null ? 0 : task.getRiskScore()
                        ))
                        .build();
                emitter.send(SseEmitter.event().name("TASK_SNAPSHOT").data(statusEvt));
                if (TaskStatus.valueOf(task.getStatus()).isTerminal()) {
                    emitter.complete();
                }
            }
        } catch (Exception ex) {
            log.debug("Failed replaying SSE state for taskId={}: {}", taskId, ex.getMessage());
            removeEmitter(taskId, emitter);
        }
    }

    private void removeEmitter(String taskId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(taskId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                subscribers.remove(taskId, list);
            }
        }
    }
}
