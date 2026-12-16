package com.sentinelflow.domain.testsupport;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;

/**
 * domain 层数据库测试的最小真实装配：
 * 组件扫描 + Mapper 扫描与生产 {@code SentinelFlowApplication} 的装配方式完全一致，
 * 只是不引入 MQ/HTTP 等外层适配器，让数据库语义测试聚焦在领域层本身。
 */
@SpringBootConfiguration
@EnableAutoConfiguration
@ComponentScan("com.sentinelflow.domain")
@MapperScan("com.sentinelflow.domain.mapper")
public class DomainTestApplication {
}
