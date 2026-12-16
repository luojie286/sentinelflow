package com.sentinelflow.llm;

import com.sentinelflow.llm.config.LlmGatewayProperties;
import com.sentinelflow.llm.support.RedisLuaRateLimiter;
import com.sentinelflow.llm.testsupport.GatewayTestStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.ServerSocket;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Redis Lua 限流器语义测试 —— 直接对真实 Redis 服务端验证(无 mock)：
 * RPM/TPM 配额的精确边界、计数窗口的 TTL 有界性与过期重置、
 * 以及 Redis 不可用时的 fail-open 降级契约(限流器故障绝不能拖垮主链路)。
 * <p>
 * 每个用例使用独立 bucket(限流键后缀)，天然互不污染。
 */
class RedisLuaRateLimiterTest {

    private static final String KEY_PREFIX = "sentinelflow:llm:rl:";

    private static LettuceConnectionFactory redisFactory;
    private static StringRedisTemplate redis;

    private LlmGatewayProperties properties;
    private RedisLuaRateLimiter limiter;

    @BeforeAll
    static void connectRealRedis() {
        GatewayTestStack.start();
        redisFactory = new LettuceConnectionFactory(
                GatewayTestStack.redisHost(), GatewayTestStack.redisPort());
        redisFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void disconnect() {
        redisFactory.destroy();
    }

    @BeforeEach
    void freshLimiter() {
        properties = new LlmGatewayProperties();
        limiter = new RedisLuaRateLimiter(fixedProvider(redis), properties);
    }

    /** ObjectProvider 非函数式接口，包装固定实例供手工构造限流器 */
    private static org.springframework.beans.factory.ObjectProvider<StringRedisTemplate>
            fixedProvider(StringRedisTemplate template) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public StringRedisTemplate getObject() {
                return template;
            }

            @Override
            public StringRedisTemplate getObject(Object... args) {
                return template;
            }

            @Override
            public StringRedisTemplate getIfAvailable() {
                return template;
            }

            @Override
            public StringRedisTemplate getIfUnique() {
                return template;
            }

            @Override
            public Iterator<StringRedisTemplate> iterator() {
                return java.util.stream.Stream.of(template).iterator();
            }
        };
    }

    // ---------- RPM 配额边界 ----------

    @Test
    void shouldPermitExactlyRpmLimitWithinWindow() {
        properties.getRateLimit().setRpmLimit(2);

        assertThat(limiter.tryAcquire("rpm-case", 1)).isTrue();
        assertThat(limiter.tryAcquire("rpm-case", 1)).isTrue();
        // 第 3 次超出 RPM=2 → 原子拒绝，且重复拒绝稳定
        assertThat(limiter.tryAcquire("rpm-case", 1)).isFalse();
        assertThat(limiter.tryAcquire("rpm-case", 1)).isFalse();
    }

    // ---------- TPM 配额边界 ----------

    @Test
    void shouldRejectWhenTpmBudgetExhausted() {
        properties.getRateLimit().setRpmLimit(100);
        properties.getRateLimit().setTpmLimit(100);

        assertThat(limiter.tryAcquire("tpm-case", 60)).isTrue();
        // 60 + 60 > 100 → 拒绝；小额度请求仍能用掉剩余预算(精确记账，非全有全无)
        assertThat(limiter.tryAcquire("tpm-case", 60)).isFalse();
        assertThat(limiter.tryAcquire("tpm-case", 40)).isTrue();
        assertThat(limiter.tryAcquire("tpm-case", 1)).isFalse();
    }

    // ---------- 窗口有界性 ----------

    @Test
    void shouldBoundCounterKeysWithWindowTtl() {
        properties.getRateLimit().setWindowSeconds(60);
        assertThat(limiter.tryAcquire("ttl-case", 1)).isTrue();

        // 计数键必须携带 (0, windowSeconds] 的 TTL：窗口过期即自动重置，绝不会永久占用内存
        Set<String> keys = redis.keys(KEY_PREFIX + "*ttl-case");
        assertThat(keys).hasSize(2);
        for (String key : keys) {
            Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
            assertThat(ttl).isGreaterThan(0L).isLessThanOrEqualTo(60L);
        }
    }

    @Test
    void shouldResetCounterAfterWindowExpires() {
        properties.getRateLimit().setRpmLimit(1);
        properties.getRateLimit().setWindowSeconds(1);

        assertThat(limiter.tryAcquire("expire-case", 1)).isTrue();
        assertThat(limiter.tryAcquire("expire-case", 1)).isFalse();

        // 等窗口真实过期(观测键消失，而非盲等固定时间)后，配额必须恢复
        await().atMost(5, TimeUnit.SECONDS).until(() ->
                Boolean.FALSE.equals(redis.hasKey(KEY_PREFIX + "rpm:expire-case")));
        assertThat(limiter.tryAcquire("expire-case", 1)).isTrue();
    }

    // ---------- 降级契约 ----------

    @Test
    void shouldFailOpenWhenRedisUnreachable() throws Exception {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        LettuceConnectionFactory deadFactory = new LettuceConnectionFactory("127.0.0.1", deadPort);
        deadFactory.afterPropertiesSet();
        StringRedisTemplate deadRedis = new StringRedisTemplate(deadFactory);
        deadRedis.afterPropertiesSet();
        try {
            RedisLuaRateLimiter deadLimiter = new RedisLuaRateLimiter(fixedProvider(deadRedis), properties);

            // Redis 不可用 → fail-open 放行：限流器自身故障绝不允许阻断主业务(契约见实现注释)
            assertThat(deadLimiter.tryAcquire("dead-redis-case", 1)).isTrue();
        } finally {
            deadFactory.destroy();
        }
    }

    @Test
    void shouldBypassRedisEntirelyWhenDisabled() {
        properties.getRateLimit().setEnabled(false);
        // 配额为 0：若限流仍生效必拒，放行即证明开关直接短路、不触碰 Redis
        properties.getRateLimit().setRpmLimit(0);
        properties.getRateLimit().setTpmLimit(0);

        assertThat(limiter.tryAcquire("disabled-case", 1)).isTrue();
    }
}
