package com.sentinelflow.llm.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.mock.MockLlmApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * llm-gateway 责任链测试的真实基础设施栈：
 * <p>
 * 1. 【真实 Redis】Testcontainers 启动 redis:7-alpine —— RPM/TPM Lua 限流与内容指纹缓存跑真 Redis；<br>
 * 2. 【真实 LLM 边界服务】项目自带 Mock LLM 服务(真实 HTTP + 真实规则评估 + X-Mock-* 故障注入契约)，
 *    其混沌面板(调用计数、延迟、故障率)作为测试观测与控制面，测试代码不产出任何假响应。
 */
public final class GatewayTestStack {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static GenericContainer<?> redis;
    private static ConfigurableApplicationContext mockLlmContext;
    private static int mockLlmPort;
    private static boolean started;

    private GatewayTestStack() {
    }

    public static synchronized void start() {
        if (started) {
            return;
        }
        redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
        redis.start();
        startMockLlm();
        started = true;
    }

    private static void startMockLlm() {
        // 与 api 测试相同的隔离策略：不加载任何应用配置文件、排除数据源自装配，
        // 全部配置显式给出，随机端口启动真实 HTTP 服务。
        mockLlmContext = new SpringApplicationBuilder(MockLlmApplication.class).run(
                "--spring.config.name=sentinelflow-mock-llm-test",
                "--spring.autoconfigure.exclude="
                        + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration",
                "--spring.application.name=sentinelflow-mock-llm",
                "--spring.main.banner-mode=off",
                "--server.port=0");
        mockLlmPort = mockLlmContext.getEnvironment().getProperty("local.server.port", Integer.class);
    }

    public static String redisHost() {
        return redis.getHost();
    }

    public static int redisPort() {
        return redis.getMappedPort(6379);
    }

    public static String mockLlmBaseUrl() {
        return "http://localhost:" + mockLlmPort;
    }

    /** Mock LLM 真实服务自身的调用计数(非测试内打点) */
    public static int primaryCalls() {
        return chaos().path("primaryRequests").asInt();
    }

    public static JsonNode chaos() {
        try {
            HttpResponse<String> res = HTTP.send(
                    HttpRequest.newBuilder(URI.create(mockLlmBaseUrl() + "/mock/chaos")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return MAPPER.readTree(res.body());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to read Mock LLM chaos panel", e);
        }
    }

    /** 通过 Mock LLM 的真实控制面调整故障/延迟参数 */
    public static void updateChaos(Map<String, Object> values) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(mockLlmBaseUrl() + "/mock/chaos"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(values)))
                    .build();
            HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to update Mock LLM chaos config", e);
        }
    }

    /** 每个用例前恢复默认：延迟归零、故障率归零 */
    public static void resetChaos() {
        updateChaos(Map.of("reset", true, "baseLatencyMs", 0, "p95LatencyMs", 0));
    }
}
