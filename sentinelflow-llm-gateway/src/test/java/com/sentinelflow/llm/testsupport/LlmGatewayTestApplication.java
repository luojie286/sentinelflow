package com.sentinelflow.llm.testsupport;

import com.sentinelflow.llm.chain.AuditLoggingFilter;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

/**
 * llm-gateway 责任链测试的最小真实装配：扫描全部真实过滤器/客户端/校验器/限流器。
 * <p>
 * 唯一排除 {@link AuditLoggingFilter}(依赖 MyBatis Mapper + MySQL 落库)——
 * 它由 api 模块的端到端测试在真实 MySQL 上验证(llm_audit_log 断言)，此处不重复拼数据库环境。
 */
@SpringBootConfiguration
// 本装配不含数据库(审计落库由 api 端到端测试覆盖)，排除共享 classpath 带来的数据源自装配
@EnableAutoConfiguration(exclude = {
        DataSourceAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class
})
@ComponentScan(
        basePackages = "com.sentinelflow.llm",
        excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = AuditLoggingFilter.class)
)
public class LlmGatewayTestApplication {
}
