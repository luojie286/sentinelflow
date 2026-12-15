package com.sentinelflow.llm.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "sentinelflow.llm")
public class LlmGatewayProperties {

    private String promptVersion = "v1.2";
    private int maxSelfHealRetries = 2;
    private ProviderConfig primary = new ProviderConfig(
            "primary-mock",
            "http://localhost:18081/v1/chat/completions",
            "mock-primary-key",
            "sentinel-primary-v1",
            8000
    );
    private ProviderConfig backup = new ProviderConfig(
            "backup-mock",
            "http://localhost:18081/backup/v1/chat/completions",
            "mock-backup-key",
            "sentinel-backup-v1",
            8000
    );
    private RateLimitConfig rateLimit = new RateLimitConfig();
    private CacheConfig cache = new CacheConfig();
    private SentinelConfig sentinel = new SentinelConfig();
    private PoolConfig slowPool = new PoolConfig();

    @Data
    public static class ProviderConfig {
        private String name;
        private String baseUrl;
        private String apiKey;
        private String model;
        private int timeoutMs;

        public ProviderConfig() {
        }

        public ProviderConfig(String name, String baseUrl, String apiKey, String model, int timeoutMs) {
            this.name = name;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
            this.timeoutMs = timeoutMs;
        }
    }

    @Data
    public static class RateLimitConfig {
        private boolean enabled = true;
        private int rpmLimit = 120;
        private int tpmLimit = 120000;
        private int windowSeconds = 60;
    }

    @Data
    public static class CacheConfig {
        private boolean enabled = true;
        private long ttlSeconds = 3600;
        private long jitterSeconds = 300;
    }

    @Data
    public static class SentinelConfig {
        private double slowRatioThreshold = 0.5;
        private int slowRtMs = 3000;
        private double exceptionRatioThreshold = 0.5;
        private int minRequestAmount = 3;
        private int statIntervalMs = 15000;
        private int timeWindowSec = 15;
    }

    @Data
    public static class PoolConfig {
        private int corePoolSize = 8;
        private int maxPoolSize = 16;
        private int queueCapacity = 32;
        private int keepAliveSeconds = 60;
    }
}
