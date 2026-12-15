package com.sentinelflow.llm.config;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Registers Sentinel sliding-window circuit breaker rules (slow call ratio + exception ratio)
 * for primary and backup LLM providers.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SentinelRuleInitializer {

    public static final String RESOURCE_LLM_PRIMARY = "llm:primary";
    public static final String RESOURCE_LLM_BACKUP = "llm:backup";

    private final LlmGatewayProperties properties;

    @PostConstruct
    public void initRules() {
        LlmGatewayProperties.SentinelConfig cfg = properties.getSentinel();
        List<DegradeRule> rules = new ArrayList<>();

        for (String resource : List.of(RESOURCE_LLM_PRIMARY, RESOURCE_LLM_BACKUP)) {
            DegradeRule slowRule = new DegradeRule(resource)
                    .setGrade(RuleConstant.DEGRADE_GRADE_RT)
                    .setCount(cfg.getSlowRtMs())
                    .setSlowRatioThreshold(cfg.getSlowRatioThreshold())
                    .setMinRequestAmount(cfg.getMinRequestAmount())
                    .setStatIntervalMs(cfg.getStatIntervalMs())
                    .setTimeWindow(cfg.getTimeWindowSec());

            DegradeRule errorRule = new DegradeRule(resource)
                    .setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO)
                    .setCount(cfg.getExceptionRatioThreshold())
                    .setMinRequestAmount(cfg.getMinRequestAmount())
                    .setStatIntervalMs(cfg.getStatIntervalMs())
                    .setTimeWindow(cfg.getTimeWindowSec());

            rules.add(slowRule);
            rules.add(errorRule);
        }

        DegradeRuleManager.loadRules(rules);
        log.info("Loaded {} Sentinel circuit breaker rules (slowRt={}ms, slowRatio={}, errRatio={}, minReq={}, window={}s)",
                rules.size(), cfg.getSlowRtMs(), cfg.getSlowRatioThreshold(),
                cfg.getExceptionRatioThreshold(), cfg.getMinRequestAmount(), cfg.getTimeWindowSec());
    }
}
