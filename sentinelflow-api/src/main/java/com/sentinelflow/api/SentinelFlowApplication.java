package com.sentinelflow.api;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.sentinelflow")
@MapperScan("com.sentinelflow.domain.mapper")
@EnableScheduling
public class SentinelFlowApplication {

    public static void main(String[] args) {
        SpringApplication.run(SentinelFlowApplication.class, args);
    }
}
