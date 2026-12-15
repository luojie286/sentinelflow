package com.sentinelflow.engine.config;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.yomahub.liteflow.thread.ExecutorBuilder;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Custom LiteFlow WHEN executor builder providing bulkhead feature-io-pool
 * wrapped by TransmittableThreadLocal so TraceId propagates into parallel feature branches.
 */
@Slf4j
public class TtlFeatureExecutorBuilder implements ExecutorBuilder {

    @Override
    public ExecutorService buildExecutor() {
        int cpu = Math.max(2, Runtime.getRuntime().availableProcessors());
        int core = Math.min(16, cpu * 2);
        int max = Math.min(32, cpu * 4);
        AtomicInteger idx = new AtomicInteger(1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                core,
                max,
                60,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128),
                r -> {
                    Thread t = new Thread(r, "feature-io-pool-" + idx.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        log.info("Initialized LiteFlow bulkhead feature-io-pool (core={}, max={}, queue=128, TTL=enabled)", core, max);
        return TtlExecutors.getTtlExecutorService(executor);
    }
}
