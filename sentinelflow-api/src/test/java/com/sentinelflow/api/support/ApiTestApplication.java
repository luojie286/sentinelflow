package com.sentinelflow.api.support;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * api 集成测试的测试装配：与生产 {@code SentinelFlowApplication} 完全一致
 * (扫描 com.sentinelflow + Mapper 扫描 + 调度开关)，仅排除 com.sentinelflow.mock。
 * <p>
 * 为什么需要排除：mock-llm 是独立部署的测试替身服务，但要在测试进程内以真实 HTTP
 * 服务方式启动它(见 {@link IntegrationTestStack})，因此它会出现在 api 的 test classpath 上。
 * 生产装配里 api 根本不依赖 mock-llm；不排除的话它的 @SpringBootApplication/Controller
 * 会被组件扫描捡进被测进程，凭空多出一套 /v1/chat/completions 与 /mock/* 端点。
 */
@SpringBootConfiguration
@EnableAutoConfiguration
@ComponentScan(
        basePackages = "com.sentinelflow",
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = "com\\.sentinelflow\\.mock.*"))
@MapperScan("com.sentinelflow.domain.mapper")
@EnableScheduling
public class ApiTestApplication {
}
