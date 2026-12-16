package com.sentinelflow.api.support;

import org.testcontainers.containers.Container;
import org.testcontainers.containers.FixedHostPortGenericContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 真实 RocketMQ 基础设施栈(Testcontainers)：NameSrv + Broker 双容器，
 * 与生产 docker-compose 完全一致的网络形态：
 * <p>
 * 1. 复用生产 broker.conf(含 {@code brokerIP1=127.0.0.1})——broker 对外通告宿主机回环地址；
 * 2. 端口 10909/10911/10912 固定映射到宿主机，宿主机上的测试 JVM 可直连 broker；
 * 3. NameSrv 通过内部网络别名 rmqnamesrv 供 broker 注册(与 compose 的 NAMESRV_ADDR 一致)。
 * <p>
 * 注意：需要宿主机 10909-10912 端口空闲(即本机 docker-compose 的 RocketMQ 未同时启动)。
 */
public final class RocketMqTestStack {

    private static final String IMAGE = "apache/rocketmq:5.3.4";

    private static Network network;
    private static GenericContainer<?> namesrv;
    private static GenericContainer<?> broker;
    private static String namesrvAddr;
    private static boolean started;

    private RocketMqTestStack() {
    }

    public static synchronized void start() {
        if (started) {
            return;
        }
        network = Network.newNetwork();

        namesrv = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withNetwork(network)
                .withNetworkAliases("rmqnamesrv")
                .withEnv("JAVA_OPT_EXT", "-server -Xms256m -Xmx256m -Xmn128m")
                .withCommand("sh", "mqnamesrv")
                .withExposedPorts(9876);
        namesrv.start();
        namesrvAddr = "localhost:" + namesrv.getMappedPort(9876);

        // 生产 broker.conf 通过 shell 写入容器后启动(不依赖文件挂载时序)，内容仍是唯一的生产配置文件
        String brokerConf = readProductionBrokerConf();
        broker = new FixedHostPortGenericContainer<>(IMAGE)
                .withNetwork(network)
                .withEnv("NAMESRV_ADDR", "rmqnamesrv:9876")
                .withEnv("JAVA_OPT_EXT", "-server -Xms512m -Xmx512m -Xmn256m")
                .withFixedExposedPort(10909, 10909)
                .withFixedExposedPort(10911, 10911)
                .withFixedExposedPort(10912, 10912)
                .withCommand("sh", "-c",
                        "printf '%s\\n' '" + brokerConf + "' > /home/rocketmq/broker.conf && "
                                + "sh mqbroker -n rmqnamesrv:9876 -c /home/rocketmq/broker.conf");
        broker.start();

        awaitBrokerRegistered();
        started = true;
    }

    public static String namesrvAddr() {
        return namesrvAddr;
    }

    /** 真实就绪检查：在 NameSrv 上执行 mqadmin clusterList，直到 broker-a 注册成功 */
    private static void awaitBrokerRegistered() {
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                Container.ExecResult result = namesrv.execInContainer(
                        "sh", "mqadmin", "clusterList", "-n", "localhost:9876");
                if (result.getExitCode() == 0 && result.getStdout().contains("broker-a")) {
                    return;
                }
            } catch (Exception ignored) {
                // NameSrv 尚未就绪，继续轮询
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for RocketMQ broker", e);
            }
        }
        throw new IllegalStateException("RocketMQ broker did not register with NameSrv within 90s");
    }

    private static String readProductionBrokerConf() {
        Path dir = Paths.get("").toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            Path candidate = dir.resolve("docker").resolve("rocketmq").resolve("broker.conf");
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate, StandardCharsets.UTF_8).trim();
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to read production broker.conf", e);
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException(
                "docker/rocketmq/broker.conf not found from " + Paths.get("").toAbsolutePath());
    }
}
