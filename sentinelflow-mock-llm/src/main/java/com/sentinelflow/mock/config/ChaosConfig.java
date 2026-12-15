package com.sentinelflow.mock.config;

import lombok.Data;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime-mutable fault injection configuration for testing SentinelFlow resilience limits.
 */
@Data
@Component
public class ChaosConfig {
    private volatile int baseLatencyMs = 120;
    private volatile int p95LatencyMs = 350;
    private volatile int timeoutLatencyMs = 10000;
    private volatile double timeoutRate = 0.0;
    private volatile double rateLimit429Rate = 0.0;
    private volatile double serverError5xxRate = 0.0;
    private volatile double badJsonRate = 0.0;
    private volatile boolean backupHealthy = true;

    private final AtomicLong primaryRequests = new AtomicLong();
    private final AtomicLong backupRequests = new AtomicLong();
    private final AtomicLong injectedFaults = new AtomicLong();

    public void reset() {
        this.baseLatencyMs = 120;
        this.p95LatencyMs = 350;
        this.timeoutLatencyMs = 10000;
        this.timeoutRate = 0.0;
        this.rateLimit429Rate = 0.0;
        this.serverError5xxRate = 0.0;
        this.badJsonRate = 0.0;
        this.backupHealthy = true;
    }
}
