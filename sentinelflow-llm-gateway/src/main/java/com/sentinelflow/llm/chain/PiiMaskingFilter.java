package com.sentinelflow.llm.chain;

import com.sentinelflow.llm.model.LlmGatewayResult;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Filter 1: Masks sensitive PII (mobile phones, 18-digit ID cards, emails, bank cards)
 * before sending any content to external LLM providers.
 */
@Component
public class PiiMaskingFilter implements LlmFilter {

    private static final Pattern MOBILE_PATTERN = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("(?<!\\d)(\\d{6})(\\d{8})(\\d{3}[0-9Xx])(?!\\d)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("([a-zA-Z0-9._%+-]{2})[a-zA-Z0-9._%+-]*(@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,})");
    private static final Pattern BANK_CARD_PATTERN = Pattern.compile("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)");

    @Override
    public int order() {
        return 10;
    }

    @Override
    public LlmGatewayResult doFilter(LlmFilterContext context, LlmFilterChain chain) {
        String raw = context.getRequest().getContent();
        String masked = mask(raw);
        context.setMaskedContent(masked);
        int estimated = Math.max(80, (masked == null ? 0 : masked.length() / 2) + 120);
        context.setEstimatedTokens(estimated);

        LlmGatewayResult result = chain.next(context);
        if (result != null && result.getMaskedContent() == null) {
            result.setMaskedContent(masked);
        }
        return result;
    }

    public static String mask(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = ID_CARD_PATTERN.matcher(input).replaceAll("$1********$3");
        out = BANK_CARD_PATTERN.matcher(out).replaceAll("$1********$2");
        out = MOBILE_PATTERN.matcher(out).replaceAll("$1****$3");
        out = EMAIL_PATTERN.matcher(out).replaceAll("$1***$2");
        return out;
    }
}
