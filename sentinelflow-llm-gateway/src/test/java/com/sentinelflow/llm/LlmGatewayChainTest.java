package com.sentinelflow.llm;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.sentinelflow.llm.config.LlmGatewayProperties;
import com.sentinelflow.llm.exception.RateLimitExceededException;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewRequest;
import com.sentinelflow.llm.service.LlmGatewayService;
import com.sentinelflow.llm.testsupport.GatewayTestStack;
import com.sentinelflow.llm.testsupport.LlmGatewayTestApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * LLM 网关责任链【防御路径】测试 —— 全部真实组件 + 真实基础设施：
 * <p>
 * 真实 Mock LLM 服务(HTTP 调用 + 真实规则评估 + X-Mock-* 故障注入)、真实 Redis(RPM/TPM Lua 限流 + 指纹缓存)、
 * 真实 Sentinel 熔断注册表、真实线程池舱壁。测试中无任何手写假响应与 mock 返回值；
 * 期望值独立取自责任链契约(主备切换、有界自愈、降级标记、限流拒绝)。
 */
@SpringBootTest(classes = LlmGatewayTestApplication.class, properties = {
        // 测试隔离：熔断规则最小请求数调高，避免 Sentinel 全局滑动窗口状态跨用例污染
        "sentinelflow.llm.sentinel.min-request-amount=1000",
        // 窗口钉死为 5 分钟：RPM 计数器从首个请求起算 windowSeconds 后过期，
        // 若用例执行跨越窗口翻转边界，计数会意外归零导致"第 3 次必拒"断言失败；
        // 钉大窗口后用例内的几次快速调用绝不可能跨窗口(窗口语义本身由 RedisLuaRateLimiterTest 覆盖)
        "sentinelflow.llm.rate-limit.window-seconds=300",
        // 舱壁拒绝路径可确定性触发：单线程 + 最小有界队列(ArrayBlockingQueue 容量必须 ≥ 1)
        "sentinelflow.llm.slow-pool.core-pool-size=1",
        "sentinelflow.llm.slow-pool.max-pool-size=1",
        "sentinelflow.llm.slow-pool.queue-capacity=1"
})
class LlmGatewayChainTest {

    @Autowired
    private LlmGatewayService gatewayService;

    @Autowired
    private ExecutorService llmSlowExecutor;

    @Autowired
    private LlmGatewayProperties properties;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void realInfraProperties(DynamicPropertyRegistry registry) {
        GatewayTestStack.start();
        registry.add("spring.data.redis.host", GatewayTestStack::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(GatewayTestStack.redisPort()));
        registry.add("sentinelflow.llm.primary.base-url",
                () -> GatewayTestStack.mockLlmBaseUrl() + "/v1/chat/completions");
        registry.add("sentinelflow.llm.backup.base-url",
                () -> GatewayTestStack.mockLlmBaseUrl() + "/backup/v1/chat/completions");
    }

    @BeforeEach
    void resetRealInfra() {
        GatewayTestStack.resetChaos();
        Set<String> keys = redisTemplate.keys("sentinelflow:llm:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    // ---------- 正常路径：PII 脱敏 + 主模型决策 ----------

    @Test
    void shouldMaskPiiAndReturnDecisionFromPrimary() {
        LlmGatewayResult result = gatewayService.evaluate(request(
                "tsk_gw_pii_001", "官方旗舰耳机，联系13812345678咨询", "hash_gw_pii_001", null));

        assertThat(result.isDegraded()).isFalse();
        assertThat(result.isFromCache()).isFalse();
        assertThat(result.getProvider()).isEqualTo("primary-mock");
        assertThat(result.getAttempts()).isEqualTo(1);
        // PII 脱敏在真实提示词组装前生效，手机号绝不裸奔进 LLM
        assertThat(result.getMaskedContent()).contains("138****5678").doesNotContain("13812345678");
        assertThat(result.getDecision().getDecision()).isEqualTo("APPROVE");
    }

    // ---------- 有界自愈重试 ----------

    @Test
    void shouldSelfHealRecoverableBadJsonWithinBoundedRetries() {
        LlmGatewayResult result = gatewayService.evaluate(request(
                "tsk_gw_heal_001", "纯棉透气运动T恤，支持七天无理由退换", "hash_gw_heal_001",
                Map.of("mockBadJson", true)));

        assertThat(result.isDegraded()).isFalse();
        // 第 1 次残缺 JSON、第 2 次自愈成功 —— 尝试次数有界且精确
        assertThat(result.getAttempts()).isEqualTo(2);
        assertThat(result.getDecision().getDecision()).isEqualTo("APPROVE");
    }

    @Test
    void shouldDegradeGracefullyWhenSelfHealRetriesExhausted() {
        LlmGatewayResult result = gatewayService.evaluate(request(
                "tsk_gw_exh_001", "健身器材促销文案", "hash_gw_exh_001",
                Map.of("mockBadJsonAlways", true)));

        // 永远残缺 → 1 + max-self-heal-retries(2) = 3 次后放弃，降级而非把脏数据传给下游
        assertThat(result.isDegraded()).isTrue();
        assertThat(result.getDecision()).isNull();
        assertThat(result.getAttempts()).isEqualTo(3);
        assertThat(result.getDegradeReason()).contains("after 3 attempts");
    }

    // ---------- 主备切换 ----------

    @Test
    void shouldFailoverToBackupWhenPrimaryServerError() {
        LlmGatewayResult result = gatewayService.evaluate(request(
                "tsk_gw_fo_001", "儿童积木玩具，环保材质", "hash_gw_fo_001",
                Map.of("mockServerError", true)));

        // 主模型 503 → 备模型(健康时忽略注入故障头)顶上，调用方无感
        assertThat(result.isDegraded()).isFalse();
        assertThat(result.getProvider()).isEqualTo("backup-mock");
        assertThat(result.getDecision().getDecision()).isEqualTo("APPROVE");
    }

    @Test
    void shouldFailoverToBackupWhenPrimaryTimesOut() {
        int originalTimeoutMs = properties.getPrimary().getTimeoutMs();
        properties.getPrimary().setTimeoutMs(700);
        try {
            LlmGatewayResult result = gatewayService.evaluate(request(
                    "tsk_gw_to_001", "户外帐篷，防雨耐磨", "hash_gw_to_001",
                    Map.of("mockTimeout", true)));

            // 主模型超时(注入 10s 慢响应，客户端 700ms 严格超时)→ 切备模型
            assertThat(result.isDegraded()).isFalse();
            assertThat(result.getProvider()).isEqualTo("backup-mock");
            assertThat(result.getDecision().getDecision()).isEqualTo("APPROVE");
        } finally {
            properties.getPrimary().setTimeoutMs(originalTimeoutMs);
        }
    }

    @Test
    void shouldThrowWhenBothProvidersRateLimited() {
        // 主备都返回 HTTP 429 → 明确抛出限流异常，让 MQ 消费层做延迟退避，绝不静默降级
        assertThatThrownBy(() -> gatewayService.evaluate(request(
                "tsk_gw_429_001", "限量球鞋发售预告", "hash_gw_429_001",
                Map.of("mockRateLimit", true, "mockFailBoth", true))))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void shouldReturnDegradedResultWhenBothProvidersDown() {
        LlmGatewayResult result = gatewayService.evaluate(request(
                "tsk_gw_down_001", "家用跑步机，静音设计", "hash_gw_down_001",
                Map.of("mockServerError", true, "mockFailBoth", true)));

        // 双侧 503 → 降级标记 + 完整失败原因链，绝不伪造决策
        assertThat(result.isDegraded()).isTrue();
        assertThat(result.getDecision()).isNull();
        assertThat(result.getDegradeReason()).contains("Primary failed").contains("Backup failed");
    }

    // ---------- 真实 Redis 集群限流(RPM/TPM Lua) ----------

    @Test
    void shouldEnforceClusterRpmLimitWithRealRedisLua() {
        int originalRpm = properties.getRateLimit().getRpmLimit();
        properties.getRateLimit().setRpmLimit(2);
        try {
            gatewayService.evaluate(request("tsk_gw_rl_001", "普通商品描述一", "hash_gw_rl_001", null));
            gatewayService.evaluate(request("tsk_gw_rl_002", "普通商品描述二", "hash_gw_rl_002", null));

            // 第 3 次超出 RPM=2 配额 → 真实 Redis Lua 原子拒绝
            assertThatThrownBy(() -> gatewayService.evaluate(
                    request("tsk_gw_rl_003", "普通商品描述三", "hash_gw_rl_003", null)))
                    .isInstanceOf(RateLimitExceededException.class);
        } finally {
            properties.getRateLimit().setRpmLimit(originalRpm);
        }
    }

    // ---------- 真实 Redis 内容指纹缓存 ----------

    @Test
    void shouldServeSecondIdenticalContentFromFingerprintCache() {
        String contentHash = "hash_gw_cache_dup";
        int llmCallsBefore = GatewayTestStack.primaryCalls();

        LlmGatewayResult first = gatewayService.evaluate(request(
                "tsk_gw_cache_001", "北欧简约落地灯，现货发售", contentHash, null));
        assertThat(first.isFromCache()).isFalse();

        LlmGatewayResult second = gatewayService.evaluate(request(
                "tsk_gw_cache_002", "北欧简约落地灯，现货发售", contentHash, null));
        assertThat(second.isFromCache()).isTrue();
        assertThat(second.getProvider()).isEqualTo("redis-cache");
        assertThat(second.getAttempts()).isZero();

        // Mock LLM 服务侧计数：两次调用只有 1 次真实 LLM 调用，第二次由真实 Redis 缓存直接顶上
        assertThat(GatewayTestStack.primaryCalls() - llmCallsBefore).isEqualTo(1);
    }

    // ---------- 舱壁隔离：慢线程池打满(线程+队列)后拒绝 ----------

    @Test
    void shouldDegradeWhenBulkheadSaturated() throws Exception {
        int llmCallsBefore = GatewayTestStack.primaryCalls();
        // 通过 Mock LLM 真实控制面把主模型调用延迟调到 2.5s(base 与 p95 必须同时调高，
        // 否则 15% 概率抽到 p95 档位瞬间返回，舱壁占不满)：
        // 调用 A 占住唯一工作线程，调用 B 占住唯一队列槽位，调用 C 必被 AbortPolicy 拒绝
        GatewayTestStack.updateChaos(Map.of("baseLatencyMs", 2500, "p95LatencyMs", 2500));

        ExecutorService caller = Executors.newFixedThreadPool(3);
        try {
            Future<LlmGatewayResult> occupyingThread = caller.submit(() -> gatewayService.evaluate(request(
                    "tsk_gw_bh_001", "占线中的商品描述", "hash_gw_bh_001", null)));

            // 等 Mock LLM 真实收到第 1 个请求(说明唯一工作线程已被占用)
            await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> GatewayTestStack.primaryCalls() - llmCallsBefore >= 1);

            Future<LlmGatewayResult> occupyingQueue = caller.submit(() -> gatewayService.evaluate(request(
                    "tsk_gw_bh_002", "排队中的商品描述", "hash_gw_bh_002", null)));
            // 等 B 真实入队：TTL 包装的慢线程池解包后观测真实队列深度，不依赖固定 sleep
            ThreadPoolExecutor slowPool = (ThreadPoolExecutor) TtlExecutors.unwrap(llmSlowExecutor);
            await().atMost(5, TimeUnit.SECONDS).until(() -> slowPool.getQueue().size() == 1);

            LlmGatewayResult rejected = gatewayService.evaluate(request(
                    "tsk_gw_bh_003", "被舱壁拒绝的商品描述", "hash_gw_bh_003", null));

            // 线程与队列双满 → 立即拒绝降级返回，绝不无限排队拖垮主业务
            assertThat(rejected.isDegraded()).isTrue();
            assertThat(rejected.getDegradeReason()).contains("Bulkhead");

            occupyingThread.get(15, TimeUnit.SECONDS);
            occupyingQueue.get(15, TimeUnit.SECONDS);
        } finally {
            GatewayTestStack.resetChaos();
            caller.shutdownNow();
        }
    }

    // ---------- 构造 ----------

    private LlmReviewRequest request(String taskId, String content, String contentHash,
                                     Map<String, Object> faultFlags) {
        return LlmReviewRequest.builder()
                .taskId(taskId)
                .bizType("PRODUCT")
                .category("GENERAL")
                .content(content)
                .contentHash(contentHash)
                .merchantCreditScore(0.9)
                .categoryPolicy("standard")
                .faultFlags(faultFlags == null ? Map.of() : faultFlags)
                .build();
    }
}
