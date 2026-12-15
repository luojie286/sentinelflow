package com.sentinelflow.domain.port;

import com.sentinelflow.domain.entity.OutboxEvent;

public interface OutboxDispatcher {
    /**
     * Dispatch an outbox event (TASK_DISPATCH -> MQ, RESULT_CALLBACK -> Webhook).
     * Throws an exception if dispatch fails so OutboxRelayJob retries with backoff.
     */
    void dispatch(OutboxEvent event) throws Exception;
}
