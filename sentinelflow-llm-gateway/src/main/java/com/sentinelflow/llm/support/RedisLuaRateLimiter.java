package com.sentinelflow.llm.support;

import com.sentinelflow.llm.config.LlmGatewayProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Cluster-wide atomic RPM + TPM rate limiter backed by Redis + Lua.
 */
@Slf4j
@Component
public class RedisLuaRateLimiter {

    private static final String RPM_KEY_PREFIX = "sentinelflow:llm:rl:rpm:";
    private static final String TPM_KEY_PREFIX = "sentinelflow:llm:rl:tpm:";

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final LlmGatewayProperties properties;
    private final DefaultRedisScript<Long> rateLimitScript;

    public RedisLuaRateLimiter(ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                               LlmGatewayProperties properties) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.properties = properties;
        this.rateLimitScript = new DefaultRedisScript<>();
        this.rateLimitScript.setLocation(new ClassPathResource("lua/llm_rpm_tpm_limit.lua"));
        this.rateLimitScript.setResultType(Long.class);
    }

    public boolean tryAcquire(String bucket, int estimatedTokens) {
        LlmGatewayProperties.RateLimitConfig cfg = properties.getRateLimit();
        if (!cfg.isEnabled()) {
            return true;
        }
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
        if (redis == null) {
            return true;
        }
        String rpmKey = RPM_KEY_PREFIX + bucket;
        String tpmKey = TPM_KEY_PREFIX + bucket;
        try {
            Long allowed = redis.execute(
                    rateLimitScript,
                    List.of(rpmKey, tpmKey),
                    String.valueOf(cfg.getRpmLimit()),
                    String.valueOf(cfg.getTpmLimit()),
                    String.valueOf(Math.max(1, estimatedTokens)),
                    String.valueOf(cfg.getWindowSeconds())
            );
            return Long.valueOf(1L).equals(allowed);
        } catch (Exception ex) {
            log.warn("Redis Lua rate limiter unavailable (fail-open to protect flow): {}", ex.getMessage());
            return true;
        }
    }
}
