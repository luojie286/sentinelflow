package com.sentinelflow.domain.support;

import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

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
                .withPassword("sentinelflow")
                // 生产 schema 由 pom 的 testResources 在构建期加入 test classpath(无副本)，
                // 容器就绪后由 Testcontainers 直接执行 —— DDL 唯一来源仍是 docker/mysql/init/01_schema.sql
                .withInitScript("01_schema.sql");
        container.start();
        return container;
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
}
