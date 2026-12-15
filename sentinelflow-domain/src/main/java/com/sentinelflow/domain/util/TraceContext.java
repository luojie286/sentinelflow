package com.sentinelflow.domain.util;

import com.alibaba.ttl.TransmittableThreadLocal;
import org.slf4j.MDC;

import java.util.UUID;

/**
 * Propagates TraceId across thread pools wrapped by TtlExecutors and syncs SLF4J MDC.
 */
public final class TraceContext {

    public static final String MDC_TRACE_ID = "traceId";
    private static final TransmittableThreadLocal<String> TRACE_ID = new TransmittableThreadLocal<>();

    private TraceContext() {
    }

    public static String getOrCreate() {
        String traceId = TRACE_ID.get();
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            set(traceId);
        }
        return traceId;
    }

    public static String get() {
        return TRACE_ID.get();
    }

    public static void set(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        TRACE_ID.set(traceId);
        MDC.put(MDC_TRACE_ID, traceId);
    }

    public static void syncMdcFromTtl() {
        String traceId = TRACE_ID.get();
        if (traceId != null && !traceId.isBlank()) {
            MDC.put(MDC_TRACE_ID, traceId);
        }
    }

    public static void clear() {
        TRACE_ID.remove();
        MDC.remove(MDC_TRACE_ID);
    }

    public static void clearMdcOnly() {
        MDC.remove(MDC_TRACE_ID);
    }
}
