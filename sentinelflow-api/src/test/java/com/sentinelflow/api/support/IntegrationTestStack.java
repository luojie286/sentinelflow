package com.sentinelflow.api.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.mock.MockLlmApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 端到端集成测试基础设施：
 * <p>
 * 1. 【真实 MySQL】Testcontainers 启动真实 MySQL 8.0 服务端 + 生产 schema(docker/mysql/init/01_schema.sql)，
 *    不使用 H2 等内存假数据库；<br>
 * 2. 【真实 LLM 边界服务】把项目自带的 Mock LLM 服务(含真实规则评估逻辑与 X-Mock-* 故障注入契约)
 *    以真实 HTTP 服务方式启动，替代测试代码里手写假响应的 stub。
 * <p>
 * 外部真实大模型(DeepSeek/Qwen)无法进入自动化测试：输出不确定、按量收费、随时被限流。
 * LLM 是唯一必须替身的边界，且替身是本项目真实维护的服务，其决策由请求内容经真实规则计算得出。
 */
public final class IntegrationTestStack {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static MySQLContainer mysql;
    private static ConfigurableApplicationContext mockLlmContext;
    private static int mockLlmPort;
    private static boolean started;

    private IntegrationTestStack() {
    }

    public static synchronized void start() {
        if (started) {
            return;
        }
        mysql = startMySql();
        startMockLlm();
        started = true;
    }

    private static MySQLContainer startMySql() {
        MySQLContainer container = new MySQLContainer(DockerImageName.parse("mysql:8.0"))
                .withDatabaseName("sentinelflow")
                .withUsername("sentinelflow")
                .withPassword("sentinelflow");
        container.start();
        applyProductionSchema(container);
        return container;
    }

    /** 容器就绪后直接执行生产 schema —— 不依赖 entrypoint 初始化时序，DDL 仍来自唯一的生产文件 */
    private static void applyProductionSchema(MySQLContainer container) {
        try (Connection conn = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword())) {
            for (String sql : readSchemaStatements()) {
                try (Statement statement = conn.createStatement()) {
                    statement.execute(sql);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to apply production schema to test MySQL", e);
        }
    }

    private static List<String> readSchemaStatements() throws Exception {
        String content = Files.readString(locateProductionSchema(), StandardCharsets.UTF_8);
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                statements.add(current.toString());
                current.setLength(0);
            }
        }
        if (!current.toString().isBlank()) {
            statements.add(current.toString());
        }
        return statements;
    }

    private static void startMockLlm() {
        // 用 --spring.config.name 隔离配置：Mock LLM 不能加载 api 的 application.yml，
        // 否则会误配数据源/Redis/MQ。它与 api 测试共享 classpath，还必须排除
        // 数据源自装配(standalone 运行时根本没有 spring-jdbc)。全部所需配置显式给出，随机端口启动真实 HTTP 服务。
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

    /** 连接参数与生产 application.yml 保持一致 */
    public static String jdbcUrl() {
        return "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/sentinelflow"
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false";
    }

    public static String username() {
        return mysql.getUsername();
    }

    public static String password() {
        return mysql.getPassword();
    }

    public static String mockLlmBaseUrl() {
        return "http://localhost:" + mockLlmPort;
    }

    /** Mock LLM 真实服务的混沌面板：主备模型真实调用计数(非测试内打点) */
    public static int mockLlmPrimaryCalls() {
        return mockLlmChaos().path("primaryRequests").asInt();
    }

    public static JsonNode mockLlmChaos() {
        try {
            HttpResponse<String> res = HTTP.send(
                    HttpRequest.newBuilder(URI.create(mockLlmBaseUrl() + "/mock/chaos")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return MAPPER.readTree(res.body());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to read Mock LLM chaos panel", e);
        }
    }

    /** Mock LLM 内置真实 Webhook 接收器已收到的回调记录 */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> webhookSinkRecords() {
        try {
            HttpResponse<String> res = HTTP.send(
                    HttpRequest.newBuilder(URI.create(mockLlmBaseUrl() + "/mock/webhook-sink")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return MAPPER.readValue(res.body(), new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("Failed to read Mock LLM webhook sink", e);
        }
    }

    private static Path locateProductionSchema() {
        Path dir = Paths.get("").toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            Path candidate = dir.resolve("docker").resolve("mysql").resolve("init").resolve("01_schema.sql");
            if (Files.exists(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException(
                "Production schema docker/mysql/init/01_schema.sql not found from " + Paths.get("").toAbsolutePath());
    }
}
