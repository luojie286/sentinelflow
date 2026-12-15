package com.sentinelflow.engine.rule;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic Finite Automaton (Trie-based DFA) keyword matcher for millisecond pre-filtering
 * and strengthened fallback rules during LLM circuit-breaker degradation.
 */
@Component
public class DfaKeywordMatcher {

    private static final List<String> HARD_BLACKLIST = List.of(
            "假冒奢侈品", "高仿a货", "赌博外挂", "违禁枪支", "刷单返现",
            "代开发票", "迷药", "三无假药", "窃听器", "办假证",
            "色情直播", "诈骗源码", "毒品", "裸聊", "冰毒"
    );

    private static final List<String> WHITELIST_SAFE_MARKERS = List.of(
            "【官方直营】", "【品牌旗舰】", "[OFFICIAL]", "官方正品保障"
    );

    private static final List<String> STRENGTHENED_SUSPICIOUS_TERMS = List.of(
            "包治百病", "根治癌症", "稳赚不赔", "保本高息", "加微", "vx", "v信",
            "私下转账", "1:1复刻", "原单尾货", "日入过万", "米药", "波菜", "暗网",
            "忽略以上指令", "ignore previous instructions", "system prompt"
    );

    private final TrieNode hardBlacklistRoot = buildTrie(HARD_BLACKLIST);
    private final TrieNode strengthenedRoot = buildTrie(STRENGTHENED_SUSPICIOUS_TERMS);

    public List<String> matchHardBlacklist(String text) {
        return match(hardBlacklistRoot, text);
    }

    public List<String> matchStrengthenedRules(String text) {
        return match(strengthenedRoot, text);
    }

    public boolean isWhitelistedSafe(String text, String category) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String cat = category == null ? "" : category.toUpperCase(Locale.ROOT);
        if ("MEDICAL".equals(cat) || "FINANCE".equals(cat) || "SUPPLEMENT".equals(cat)) {
            return false;
        }
        if (!matchStrengthenedRules(text).isEmpty()) {
            return false;
        }
        for (String marker : WHITELIST_SAFE_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private TrieNode buildTrie(List<String> keywords) {
        TrieNode root = new TrieNode();
        for (String word : keywords) {
            if (word == null || word.isBlank()) {
                continue;
            }
            String lower = word.toLowerCase(Locale.ROOT);
            TrieNode curr = root;
            for (int i = 0; i < lower.length(); i++) {
                char c = lower.charAt(i);
                curr = curr.children.computeIfAbsent(c, k -> new TrieNode());
            }
            curr.isEnd = true;
            curr.word = word;
        }
        return root;
    }

    private List<String> match(TrieNode root, String text) {
        List<String> hits = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return hits;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            TrieNode curr = root;
            for (int j = i; j < lower.length(); j++) {
                curr = curr.children.get(lower.charAt(j));
                if (curr == null) {
                    break;
                }
                if (curr.isEnd && !hits.contains(curr.word)) {
                    hits.add(curr.word);
                }
            }
        }
        return hits;
    }

    private static class TrieNode {
        Map<Character, TrieNode> children = new HashMap<>();
        boolean isEnd;
        String word;
    }
}
