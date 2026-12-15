package com.sentinelflow.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.llm.chain.PiiMaskingFilter;
import com.sentinelflow.llm.support.LlmOutputSchemaValidator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LlmGatewayComponentsTest {

    private final LlmOutputSchemaValidator validator = new LlmOutputSchemaValidator(new ObjectMapper());

    @Test
    void shouldMaskMobileIdCardAndEmailPii() {
        String raw = "联系13812345678，身份证110101199001011234，邮箱alice.smith@example.com";
        String masked = PiiMaskingFilter.mask(raw);

        assertThat(masked).doesNotContain("13812345678");
        assertThat(masked).contains("138****5678");
        assertThat(masked).doesNotContain("110101199001011234");
        assertThat(masked).contains("110101********1234");
        assertThat(masked).doesNotContain("alice.smith@example.com");
        assertThat(masked).contains("al***@example.com");
    }

    @Test
    void shouldValidateValidAndMarkdownFencedJson() {
        String validJson = """
                ```json
                {
                  "decision": "REJECT",
                  "riskScore": 0.91,
                  "confidence": 0.94,
                  "violationTags": ["COUNTERFEIT_HINT"],
                  "reason": "Detected implicit counterfeit keywords"
                }
                ```
                """;
        var res = validator.validateAndParse(validJson);
        assertThat(res.valid()).isTrue();
        assertThat(res.decision().getDecision()).isEqualTo("REJECT");
        assertThat(res.decision().getRiskScore()).isEqualTo(0.91);
    }

    @Test
    void shouldRejectInvalidSchemaAndReportExactErrors() {
        String badJson = "{\"decision\":\"MAYBE\",\"riskScore\":1.5,\"extra\":true}";
        var res = validator.validateAndParse(badJson);

        assertThat(res.valid()).isFalse();
        assertThat(res.errors()).isNotEmpty();
    }
}
