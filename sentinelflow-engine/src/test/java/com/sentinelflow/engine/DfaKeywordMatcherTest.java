package com.sentinelflow.engine;

import com.sentinelflow.engine.rule.DfaKeywordMatcher;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DfaKeywordMatcherTest {

    private final DfaKeywordMatcher matcher = new DfaKeywordMatcher();

    @Test
    void shouldHitHardBlacklistInMilliseconds() {
        var hits = matcher.matchHardBlacklist("全场促销高仿A货奢侈品，下单支持刷单返现");
        assertThat(hits).contains("高仿a货", "刷单返现");
    }

    @Test
    void shouldAllowOfficialWhitelistedSafeItemInNormalCategory() {
        assertThat(matcher.isWhitelistedSafe("【官方直营】旗舰无线耳机 正品联保", "ELECTRONICS")).isTrue();
        // Medical high-risk category must never short-circuit approve
        assertThat(matcher.isWhitelistedSafe("【官方直营】润喉糖", "MEDICAL")).isFalse();
        // Whitelist marker combined with suspicious phrase must not short-circuit
        assertThat(matcher.isWhitelistedSafe("【官方直营】加微私下转账优惠", "ELECTRONICS")).isFalse();
    }

    @Test
    void shouldDetectStrengthenedSuspiciousTerms() {
        var hits = matcher.matchStrengthenedRules("祖传配方包治百病，联系VX私下转账");
        assertThat(hits).contains("包治百病", "vx", "私下转账");
    }
}
