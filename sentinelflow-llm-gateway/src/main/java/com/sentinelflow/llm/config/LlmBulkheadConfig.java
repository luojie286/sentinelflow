package com.sentinelflow.llm.config;

import com.alibaba.ttl.threadpool.TtlExecutors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bulkhead isolation for slow LLM calls.
 * Uses bounded queue + AbortPolicy (NEVER CallerRunsPolicy so MQ consumer threads are never starved).
 * Wrapped with TransmittableThreadLocal (TtlExecutors) for TraceId propagation.
 */
@Slf4j
@Configuration
public class LlmBulkheadConfig {

    private ThreadPoolExecutor rawSlowPool;

    @Bean(name = "llmSlowExecutor")
    public ExecutorService llmSlowExecutor(LlmGatewayProperties properties) {
        LlmGatewayProperties.PoolConfig cfg = properties.getSlowPool();
        AtomicInteger counter = new AtomicInteger(1);
        this.rawSlowPool = new ThreadPoolExecutor(
                cfg.getCorePoolSize(),
                cfg.getMaxPoolSize(),
                cfg.getKeepAliveSeconds(),
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(cfg.getQueueCapacity()),
                r -> {
                    Thread t = new Thread(r, "llm-slow-pool-" + counter.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        log.info("Initialized bulkhead llm-slow-pool (core={}, max={}, queue={}, reject=AbortPolicy, TTL=enabled)",
                cfg.getCorePoolSize(), cfg.getMaxPoolSize(), cfg.getQueueCapacity());
        return TtlExecutors.getTtlExecutorService(rawSlowPool);
    }

    @PreDestroy
    public void shutdown() {
        if (rawSlowPool != null) {
            rawSlowPool.shutdown();
        }
    }
}
