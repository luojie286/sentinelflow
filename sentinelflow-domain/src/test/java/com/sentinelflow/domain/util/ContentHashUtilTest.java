package com.sentinelflow.domain.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 内容指纹哈希契约测试 —— 指纹是 LLM 指纹缓存的缓存键，
 * 必须对空白/大小写归一化稳定、对内容与类目敏感、对 null 输入安全。
 */
class ContentHashUtilTest {

    @Test
    void shouldProduceStableSha256HexOf64Chars() {
        String hash = ContentHashUtil.sha256("ELECTRONICS", "旗舰无线耳机");
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(ContentHashUtil.sha256("ELECTRONICS", "旗舰无线耳机")).isEqualTo(hash);
    }

    @Test
    void shouldNormalizeWhitespaceAndCaseBeforeHashing() {
        String plain = ContentHashUtil.sha256("electronics", "Flagship Wireless Earbuds");
        String messy = ContentHashUtil.sha256("  ELECTRONICS ", "  Flagship   Wireless\tEarbuds  ");
        assertThat(messy).isEqualTo(plain);
    }

    @Test
    void shouldBeSensitiveToContentAndCategory() {
        String base = ContentHashUtil.sha256("ELECTRONICS", "旗舰无线耳机");
        assertThat(ContentHashUtil.sha256("ELECTRONICS", "旗舰无线耳机 Pro")).isNotEqualTo(base);
        assertThat(ContentHashUtil.sha256("FASHION", "旗舰无线耳机")).isNotEqualTo(base);
    }

    @Test
    void shouldTreatNullCategoryAndContentAsEmpty() {
        assertThat(ContentHashUtil.sha256(null, null))
                .isEqualTo(ContentHashUtil.sha256("", ""))
                .isEqualTo(ContentHashUtil.sha256(null, "  "));
    }
}
