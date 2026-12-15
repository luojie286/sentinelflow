package com.sentinelflow.domain.enums;

public enum TaskStatus {
    PENDING,
    RUNNING,
    MANUAL_REVIEW,
    APPROVED,
    REJECTED,
    FAILED;

    public boolean isTerminal() {
        return this == APPROVED || this == REJECTED || this == FAILED;
    }
}
