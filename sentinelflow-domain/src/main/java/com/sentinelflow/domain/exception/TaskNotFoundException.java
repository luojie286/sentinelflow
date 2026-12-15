package com.sentinelflow.domain.exception;

public class TaskNotFoundException extends RuntimeException {
    public TaskNotFoundException(String taskId) {
        super("Review task not found: " + taskId);
    }
}
