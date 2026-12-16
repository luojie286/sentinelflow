package com.sentinelflow.api.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * api 集成测试公共基类：真实 HTTP(内嵌 Tomcat) + 真实 MySQL 容器 + 真实 Mock LLM 服务。
 * 具体场景在子类中定义，共享同一份 Spring 上下文与真实基础设施栈。
 * <p>
 * <b>用例隔离约定</b>：提交了审核任务的用例必须等任务到达<b>稳定态</b>——终态或
 * MANUAL_REVIEW 挂起点(用 {@link #awaitTerminal} 或等待 MANUAL_REVIEW 的断言)，即异步链路
 * (in-memory MQ 消费、延迟重试)已完全排空——才能结束。在途任务泄漏到后续用例会在清库后报
 * "Review task not found"噪音，更会污染 Mock LLM 全局调用计数的差值断言。
 * <p>
 * 测试装配使用 {@link ApiTestApplication}：与生产 SentinelFlowApplication 一致，
 * 仅排除 com.sentinelflow.mock(测试替身服务，详见该类注释)。
 */
@SpringBootTest(classes = ApiTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class ApiIntegrationTestBase {

    protected static final ObjectMapper MAPPER = new ObjectMapper();
    protected static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void realStackProperties(DynamicPropertyRegistry registry) {
        IntegrationTestStack.start();
        registry.add("spring.datasource.url", IntegrationTestStack::jdbcUrl);
        registry.add("spring.datasource.username", IntegrationTestStack::username);
        registry.add("spring.datasource.password", IntegrationTestStack::password);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("sentinelflow.llm.primary.base-url",
                () -> IntegrationTestStack.mockLlmBaseUrl() + "/v1/chat/completions");
        registry.add("sentinelflow.llm.backup.base-url",
                () -> IntegrationTestStack.mockLlmBaseUrl() + "/backup/v1/chat/completions");
    }

    /**
     * 每个用例前清空全部业务表：容器跨用例共享，而测试夹具使用固定的 taskId/bizId，
     * 必须从干净库开始，否则同一 JVM 内重跑(或跨类复用)时唯一键冲突/幂等命中会让
     * "首次提交"类断言失效。
     */
    @BeforeEach
    void cleanRealDatabase() {
        jdbcTemplate.update("DELETE FROM outbox_event");
        jdbcTemplate.update("DELETE FROM node_execution_log");
        jdbcTemplate.update("DELETE FROM llm_audit_log");
        jdbcTemplate.update("DELETE FROM review_task");
    }

    protected String apiBase() {
        return "http://localhost:" + port;
    }

    protected HttpResponse<String> post(String path, String jsonBody) throws Exception {
        return post(path, jsonBody, null);
    }

    protected HttpResponse<String> post(String path, String jsonBody, String traceId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(apiBase() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (traceId != null) {
            builder.header("X-Trace-Id", traceId);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(apiBase() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    protected JsonNode getDetail(String taskId) throws Exception {
        HttpResponse<String> res = get("/api/v1/reviews/" + taskId);
        assertThat(res.statusCode()).isEqualTo(200);
        return MAPPER.readTree(res.body());
    }

    /**
     * 等待任务到达终态(APPROVED/REJECTED/FAILED)。预期走完自动链路的用例在结束前必须调用，
     * 确保异步执行链路完全排空、不泄漏到后续用例(见类注释的隔离约定；MANUAL_REVIEW 挂起类用例
     * 用等待 MANUAL_REVIEW 的断言达到同样的排空效果)。
     */
    protected void awaitTerminal(String taskId) throws Exception {
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> {
            String status = getDetail(taskId).get("status").asText();
            assertThat(status).isIn("APPROVED", "REJECTED", "FAILED");
        });
    }

    /**
     * 订阅 SSE 流并在后台采集事件。测试可通过 {@link SseStream#events()} 配合
     * Awaitility 等待特定事件，不依赖固定 sleep。
     */
    protected SseStream openSse(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(apiBase() + path))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        try {
            HttpResponse<java.io.InputStream> response =
                    HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new SseStream(response.body());
        } catch (IOException e) {
            throw new IllegalStateException("SSE 连接失败: " + path, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("SSE 连接被中断: " + path, e);
        }
    }

    /** 采集到流自然结束或等待超时后关闭，返回全部事件(每个事件按"event:xxx\ndata:{...}"整体收集) */
    protected List<String> readSseEvents(String path, long waitMs) throws Exception {
        try (SseStream stream = openSse(path)) {
            stream.awaitEnd(waitMs);
            return new ArrayList<>(stream.events());
        }
    }

    /** SSE 采集句柄：后台线程持续读流，事件线程安全可随时读取 */
    protected static final class SseStream implements AutoCloseable {
        private final java.io.InputStream body;
        private final ExecutorService reader = Executors.newSingleThreadExecutor();
        private final Future<?> reading;
        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        SseStream(java.io.InputStream body) {
            this.body = body;
            this.reading = reader.submit(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(body, StandardCharsets.UTF_8))) {
                    StringBuilder current = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (current.length() > 0) {
                                events.add(current.toString());
                                current.setLength(0);
                            }
                        } else {
                            if (current.length() > 0) {
                                current.append('\n');
                            }
                            current.append(line);
                        }
                    }
                    if (current.length() > 0) {
                        events.add(current.toString());
                    }
                } catch (IOException ignored) {
                    // 流被主动关闭即停止采集
                }
            });
        }

        /** 已采集到的事件(线程安全)，可配合 Awaitility 等待特定事件出现 */
        public List<String> events() {
            return events;
        }

        /** 等流自然结束(终态任务服务端会 complete)；超时即视为采集窗口结束 */
        public void awaitEnd(long waitMs) throws Exception {
            try {
                reading.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // 超时即视为采集窗口结束
            }
        }

        @Override
        public void close() {
            try {
                body.close();
            } catch (IOException ignored) {
            }
            try {
                reading.get(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
            reader.shutdownNow();
        }
    }
}
