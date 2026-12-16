package com.sentinelflow.domain.util;

import com.alibaba.ttl.threadpool.TtlExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TraceId 跨线程透传契约测试 —— TraceContext 是全链路追踪的载体，
 * 必须经 TtlExecutors 包装的线程池透传(消息表/审计日志/LLM 请求头里的 traceId 依赖它)，
 * 并与 SLF4J MDC 保持同步。
 */
class TraceContextTest {

    @AfterEach
    void cleanup() {
        TraceContext.clear();
    }

    @Test
    void shouldGenerateStableTraceIdWithinThread() {
        String first = TraceContext.getOrCreate();
        assertThat(first).hasSize(16);
        assertThat(TraceContext.getOrCreate()).isEqualTo(first);
        assertThat(TraceContext.get()).isEqualTo(first);
    }

    @Test
    void shouldPropagateTraceIdThroughTtlWrappedExecutor() throws Exception {
        // 先清干净本线程：TransmittableThreadLocal 继承自 InheritableThreadLocal，
        // 其他测试遗留在 JUnit 线程上的值会被新建工作线程继承，干扰断言
        TraceContext.clear();
        ExecutorService raw = Executors.newSingleThreadExecutor();
        ExecutorService ttl = TtlExecutors.getTtlExecutorService(raw);
        try {
            // 先预热工作线程：证明透传来自 TTL 任务级回放，而非线程创建时的继承
            ttl.submit(() -> "warm").get(5, TimeUnit.SECONDS);
            TraceContext.set("trace-ttl-001");
            Future<String> propagated = ttl.submit(TraceContext::get);
            assertThat(propagated.get(5, TimeUnit.SECONDS)).isEqualTo("trace-ttl-001");
        } finally {
            ttl.shutdownNow();
        }
    }

    @Test
    void shouldNotPropagateThroughUnwrappedExecutor() throws Exception {
        // 未经过 TtlExecutors 包装的线程池不携带 TraceId(TransmittableThreadLocal 继承自
        // InheritableThreadLocal，线程创建时的继承不可依赖)——这正是生产代码所有自建线程池
        // 都必须用 TtlExecutors 包装的原因(防退化回归)
        TraceContext.clear();
        ExecutorService raw = Executors.newSingleThreadExecutor();
        try {
            // 预热工作线程(此时无 TraceId，继承值为空)，排除线程创建时继承的干扰
            raw.submit(() -> "warm").get(5, TimeUnit.SECONDS);
            TraceContext.set("trace-raw-001");
            Future<String> propagated = raw.submit(TraceContext::get);
            assertThat(propagated.get(5, TimeUnit.SECONDS)).isNull();
        } finally {
            raw.shutdownNow();
        }
    }

    @Test
    void shouldSyncAndClearMdcIndependentlyOfTtl() {
        TraceContext.set("trace-mdc-001");
        assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isEqualTo("trace-mdc-001");

        // 只清 MDC 不清 TTL：日志上下文可独立复位(线程池复用场景)，TTL 仍可回灌
        TraceContext.clearMdcOnly();
        assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isNull();
        assertThat(TraceContext.get()).isEqualTo("trace-mdc-001");

        TraceContext.syncMdcFromTtl();
        assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isEqualTo("trace-mdc-001");

        TraceContext.clear();
        assertThat(TraceContext.get()).isNull();
        assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isNull();
    }

    @Test
    void shouldIgnoreBlankTraceIdOnSet() {
        String generated = TraceContext.getOrCreate();
        TraceContext.set("  ");
        assertThat(TraceContext.get()).isEqualTo(generated);
        TraceContext.set(null);
        assertThat(TraceContext.get()).isEqualTo(generated);
    }
}
