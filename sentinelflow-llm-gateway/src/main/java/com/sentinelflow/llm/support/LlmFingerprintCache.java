package com.sentinelflow.llm.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.llm.config.LlmGatewayProperties;
import com.sentinelflow.llm.model.LlmReviewDecision;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Content-fingerprint Redis cache with randomized TTL jitter to prevent cache avalanche.
 */
@Slf4j
@Component
public class LlmFingerprintCache {

    private static final String CACHE_KEY_PREFIX = "sentinelflow:llm:cache:";

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectMapper objectMapper;
    private final LlmGatewayProperties properties;

    public LlmFingerprintCache(ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                               ObjectMapper objectMapper,
                               LlmGatewayProperties properties) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public Optional<LlmReviewDecision> get(String contentHash) {
        if (!properties.getCache().isEnabled() || contentHash == null || contentHash.isBlank()) {
            return Optional.empty();
        }
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
        if (redis == null) {
            return Optional.empty();
        }
        try {
            String json = redis.opsForValue().get(CACHE_KEY_PREFIX + contentHash);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, LlmReviewDecision.class));
        } catch (Exception ex) {
            log.warn("Failed to read LLM fingerprint cache for hash={}: {}", contentHash, ex.getMessage());
            return Optional.empty();
        }
    }

    public void put(String contentHash, LlmReviewDecision decision) {
        if (!properties.getCache().isEnabled() || contentHash == null || decision == null) {
            return;
        }
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            long baseTtl = Math.max(30, properties.getCache().getTtlSeconds());
            long jitter = properties.getCache().getJitterSeconds() > 0
                    ? ThreadLocalRandom.current().nextLong(0, properties.getCache().getJitterSeconds() + 1)
                    : 0;
            String json = objectMapper.writeValueAsString(decision);
            redis.opsForValue().set(CACHE_KEY_PREFIX + contentHash, json, Duration.ofSeconds(baseTtl + jitter));
        } catch (Exception ex) {
            log.warn("Failed to write LLM fingerprint cache for hash={}: {}", contentHash, ex.getMessage());
        }
    }
}
