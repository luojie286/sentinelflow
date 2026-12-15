package com.sentinelflow.llm.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.sentinelflow.llm.model.LlmReviewDecision;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class LlmOutputSchemaValidator {

    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;
    private final JsonSchema schema;

    public LlmOutputSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        try (InputStream is = new ClassPathResource("schemas/llm-review-decision.schema.json").getInputStream()) {
            this.schema = factory.getSchema(is);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load llm-review-decision.schema.json", e);
        }
    }

    public ValidationResult validateAndParse(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return ValidationResult.invalid(List.of("Empty response body from LLM"));
        }
        String candidate = extractJsonCandidate(rawContent.trim());
        JsonNode node;
        try {
            node = objectMapper.readTree(candidate);
        } catch (Exception e) {
            return ValidationResult.invalid(List.of("Invalid JSON syntax: " + e.getMessage()));
        }
        if (node == null || !node.isObject()) {
            return ValidationResult.invalid(List.of("Root JSON value must be an object"));
        }

        Set<ValidationMessage> errors = schema.validate(node);
        if (!errors.isEmpty()) {
            List<String> msgs = errors.stream().map(ValidationMessage::getMessage).sorted().toList();
            return ValidationResult.invalid(msgs);
        }

        try {
            LlmReviewDecision decision = objectMapper.treeToValue(node, LlmReviewDecision.class);
            return ValidationResult.valid(decision);
        } catch (Exception e) {
            return ValidationResult.invalid(List.of("Failed to bind JSON to LlmReviewDecision: " + e.getMessage()));
        }
    }

    private String extractJsonCandidate(String text) {
        Matcher matcher = CODE_FENCE_PATTERN.matcher(text);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    public record ValidationResult(boolean valid, LlmReviewDecision decision, List<String> errors) {
        public static ValidationResult valid(LlmReviewDecision decision) {
            return new ValidationResult(true, decision, List.of());
        }

        public static ValidationResult invalid(List<String> errors) {
            return new ValidationResult(false, null, errors);
        }
    }
}
