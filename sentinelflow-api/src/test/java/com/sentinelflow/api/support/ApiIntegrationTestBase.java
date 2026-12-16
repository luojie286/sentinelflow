package com.sentinelflow.api.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/**
 * api 集成测试公共基类：真实 HTTP(内嵌 Tomcat) + 真实 MySQL 容器 + 真实 Mock LLM 服务。
 * 具体场景在子类中定义，共享同一份 Spring 上下文与真实基础设施栈。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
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
     * 订阅 SSE 流并采集事件，直到流自然结束(终态任务服务端会 complete)或等待超时。
     * 每个 SSE 事件按"event:xxx\ndata:{...}"整体收集。
     */
    protected List<String> readSseEvents(String path, long waitMs) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(apiBase() + path))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<java.io.InputStream> response =
                HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());

        List<String> events = Collections.synchronizedList(new ArrayList<>());
        ExecutorService reader = Executors.newSingleThreadExecutor();
        Future<?> reading = reader.submit(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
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
        try {
            reading.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 超时即视为采集窗口结束
        } finally {
            try {
                response.body().close();
            } catch (IOException ignored) {
            }
            reading.get(3, TimeUnit.SECONDS);
            reader.shutdownNow();
        }
        return events;
    }
}
