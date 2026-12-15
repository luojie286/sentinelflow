package com.sentinelflow.domain.model;

import com.sentinelflow.domain.entity.ReviewTask;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SubmitReviewResult {
    private ReviewTask task;
    private boolean idempotentHit;
}
