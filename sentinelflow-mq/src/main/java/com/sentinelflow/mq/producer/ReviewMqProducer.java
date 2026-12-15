package com.sentinelflow.mq.producer;

import com.sentinelflow.mq.model.ReviewTaskMessage;

public interface ReviewMqProducer {
    void sendTask(ReviewTaskMessage message) throws Exception;

    void sendDelayedRetry(ReviewTaskMessage message, int attempt) throws Exception;

    void sendToDlq(ReviewTaskMessage message) throws Exception;
}
