package com.sentinelflow.domain.support;

import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 测试专用【真实】MySQL 8.0 容器(Testcontainers)。
 * <p>
 * 与 H2 等"内存假数据库"的本质区别：
 * 1. 跑的是与生产完全一致的 MySQL 8.0 服务端二进制，SQL 方言、JSON 列、索引行为零差异；
 * 2. 用生产 schema(docker/mysql/init/01_schema.sql)初始化，测试 DDL 与生产 DDL 不可能漂移；
 * 3. 每个测试 JVM 起一个全新实例，测试之间不共享脏数据。
 */
public final class RealMySql {

    private static final String DB_NAME = "sentinelflow";
    private static final int MYSQL_PORT = 3306;
    private static final MySQLContainer CONTAINER = startContainer();

    private RealMySql() {
    }

    private static MySQLContainer startContainer() {
        MySQLContainer container = new MySQLContainer(DockerImageName.parse("mysql:8.0"))
                .withDatabaseName(DB_NAME)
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

    /** 连接参数与生产 application.yml 保持一致(时区、字符集、公钥检索等) */
    public static String jdbcUrl() {
        return "jdbc:mysql://" + CONTAINER.getHost() + ":" + CONTAINER.getMappedPort(MYSQL_PORT) + "/" + DB_NAME
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false";
    }

    public static String username() {
        return CONTAINER.getUsername();
    }

    public static String password() {
        return CONTAINER.getPassword();
    }

    /** 从当前工作目录逐级向上定位生产 schema(兼容 IDE 与 Maven 各种工作目录) */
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
