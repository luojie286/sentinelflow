package com.sentinelflow.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.HashMap;
import java.util.Map;

@Data
public class SubmitReviewRequest {

    @NotBlank(message = "bizType is required")
    @Pattern(regexp = "PRODUCT|UGC", message = "bizType must be PRODUCT or UGC")
    private String bizType;

    @NotBlank(message = "bizId is required")
    @Size(max = 64, message = "bizId max length is 64")
    private String bizId;

    @NotBlank(message = "content is required")
    @Size(max = 8000, message = "content max length is 8000")
    private String content;

    @NotBlank(message = "category is required")
    @Size(max = 64, message = "category max length is 64")
    private String category;

    @Size(max = 64)
    private String merchantId;

    @Size(max = 32)
    private String riskLevel;

    @Size(max = 256)
    private String callbackUrl;

    /**
     * Optional chaos/fault injection flags for testing:
     * mockTimeout, mockBadJson, mockBadJsonAlways, mockRateLimit, mockServerError, mockFailBoth, failAfterLlm
     */
    private Map<String, Object> faultFlags = new HashMap<>();
}
