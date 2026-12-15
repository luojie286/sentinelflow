package com.sentinelflow.domain.port;

import com.sentinelflow.domain.model.TaskSseEvent;

public interface TaskEventPublisher {
    void publish(TaskSseEvent event);
}
