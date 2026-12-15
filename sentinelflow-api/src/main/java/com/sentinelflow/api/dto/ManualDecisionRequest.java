package com.sentinelflow.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ManualDecisionRequest {

    @NotBlank(message = "decision is required")
    @Pattern(regexp = "APPROVED|REJECTED", message = "decision must be APPROVED or REJECTED")
    private String decision;

    @NotBlank(message = "reason is required")
    @Size(max = 400, message = "reason max length is 400")
    private String reason;

    @Size(max = 64)
    private String reviewer;

    /**
     * Optimistic lock version from GET /api/v1/reviews/{taskId}
     */
    private Integer version;
}
