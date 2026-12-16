package com.sentinelflow.engine.node;

import com.sentinelflow.api.support.ApiTestApplication;
import com.sentinelflow.api.support.ApiIntegrationTestBase;
import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewDecision;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ArbitrateNode 确定性仲裁矩阵测试 —— 覆盖全部仲裁规则分支：
 * 硬规则红线否决、高类目红线(含 VIP 极端自信豁免)、置信度/风险分带、高置信拒绝、
 * 高风险商户守卫、缓存来源仲裁、LLM 降级兜底矩阵。
 * <p>
 * 测试方式：向真实仲裁节点输入【明确指定的决策输入】(与向 DFA 匹配器传字符串同理)，
 * 断言真实 MySQL 落库的终态/决策来源/理由 —— 期望值独立取自仲裁契约，非程序输出回抄。
 */
// 本类位于 engine.node 包(调用 protected doProcess)，包上查找不到 @SpringBootTest 自动装配的
// @SpringBootConfiguration，故显式指定与基类一致的测试装配(ApiTestApplication)与运行环境
@SpringBootTest(classes = ApiTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ArbitrateNodeMatrixTest extends ApiIntegrationTestBase {

    @Autowired
    private ArbitrateNode arbitrateNode;

    @Autowired
    private TaskStateMachineService stateMachineService;

    // ---------- 常规决策带 ----------

    @Test
    void shouldApproveHighConfidenceCleanDecision() throws Exception {
        String taskId = createRunningTask("ARB_001");
        ReviewContext ctx = ctxFor(taskId, "轻便折叠旅行背包，多色可选", "GENERAL");
        ctx.setLlmResult(llmResult("APPROVE", 0.07, 0.94));

        arbitrateNode.doProcess(ctx);

        assertFinalState(taskId, "APPROVED", "LLM", "High-confidence approve");
    }

    @Test
    void shouldRejectHighConfidenceViolation() throws Exception {
        String taskId = createRunningTask("ARB_002");
        ReviewContext ctx = ctxFor(taskId, "奢侈品牌同款箱包，工厂直发", "FASHION");
        ctx.setLlmResult(llmResult("REJECT", 0.91, 0.92));

        arbitrateNode.doProcess(ctx);

        assertFinalState(taskId, "REJECTED", "LLM", "High-confidence reject");
    }

    @Test
    void shouldRouteUncertainDecisionToManualReviewBand() throws Exception {
        String taskId = createRunningTask("ARB_003");
        ReviewContext ctx = ctxFor(taskId, "效果神奇的保健产品", "GENERAL");
        ctx.setLlmResult(llmResult("UNCERTAIN", 0.58, 0.62));

        arbitrateNode.doProcess(ctx);

        assertFinalState(taskId, "MANUAL_REVIEW", "LLM", "manual-review band");
    }

    @Test
    void shouldRouteLowConfidenceApproveToManualReviewBand() throws Exception {
        String taskId = createRunningTask("ARB_004");
        ReviewContext ctx = ctxFor(taskId, "普通日用百货商品", "GENERAL");
        ctx.setLlmResult(llmResult("APPROVE", 0.20, 0.55));

        arbitrateNode.doProcess(ctx);

        // 置信度 0.55 < 0.80 → 低置信不允许自动放行
        assertFinalState(taskId, "MANUAL_REVIEW", "LLM", "manual-review band");
    }

    // ---------- 红线守卫 ----------

    @Test
    void shouldLetHardRuleRedlineOverrideLlmApprove() throws Exception {
        String taskId = createRunningTask("ARB_005");
        ReviewContext ctx = ctxFor(taskId, "优惠促销，加微私下转账有折扣", "GENERAL");
        ctx.setLlmResult(llmResult("APPROVE", 0.10, 0.95));

        arbitrateNode.doProcess(ctx);

        // LLM 放行但命中强化规则(私下转账/加微) → 硬规则红线一票否决
        assertFinalState(taskId, "MANUAL_REVIEW", "LLM", "Hard-rule redline overrode LLM APPROVE");
    }

    @Test
    void shouldEnforceHighRiskCategoryRedlineOnApprove() throws Exception {
        String taskId = createRunningTask("ARB_006");
        ReviewContext ctx = ctxFor(taskId, "温和草本润喉糖", "MEDICAL");
        ctx.setHighRiskCategory(true);
        ctx.setLlmResult(llmResult("APPROVE", 0.10, 0.90));

        arbitrateNode.doProcess(ctx);

        assertFinalState(taskId, "MANUAL_REVIEW", "LLM", "redline requires manual review");
    }

    @Test
    void shouldBypassCategoryRedlineOnlyForVipUltraConfidentApprove() throws Exception {
        String taskId = createRunningTask("ARB_007");
        ReviewContext ctx = ctxFor(taskId, "官方旗舰店医疗器械，资质齐全", "MEDICAL");
        ctx.setHighRiskCategory(true);
        ctx.setMerchantTier("VIP");
        ctx.setLlmResult(llmResult("APPROVE", 0.04, 0.96));

        arbitrateNode.doProcess(ctx);

        // VIP + 置信度≥0.95 + 风险≤0.05 的极端自信白名单是唯一豁免通道
        assertFinalState(taskId, "APPROVED", "LLM", "High-confidence approve");
    }

    @Test
    void shouldEnforceHighRiskMerchantGuard() throws Exception {
        String taskId = createRunningTask("ARB_008");
        ReviewContext ctx = ctxFor(taskId, "新款潮流服饰预售", "FASHION");
        ctx.setMerchantTier("HIGH_RISK");
        ctx.setLlmResult(llmResult("APPROVE", 0.30, 0.90));

        arbitrateNode.doProcess(ctx);

        assertFinalState(taskId, "MANUAL_REVIEW", "LLM", "High-risk merchant tier");
    }

    // ---------- 缓存来源 ----------

    @Test
    void shouldArbitrateCacheHitUnderCacheSource() throws Exception {
        String taskId = createRunningTask("ARB_009");
        ReviewContext ctx = ctxFor(taskId, "重复内容的商品描述", "GENERAL");
        ctx.setCacheHit(true);
        ctx.setCachedDecision(LlmReviewDecision.builder()
                .decision("UNCERTAIN").riskScore(0.58).confidence(0.62)
                .violationTags(List.of()).reason("cached borderline").build());

        arbitrateNode.doProcess(ctx);

        // 缓存命中同样必须过仲裁，且决策来源标记为 CACHE
        assertFinalState(taskId, "MANUAL_REVIEW", "CACHE", "[Cache]");
    }

    // ---------- LLM 降级兜底矩阵 ----------

    @Test
    void shouldApproveCleanLowRiskContentWhenLlmDegraded() throws Exception {
        String taskId = createRunningTask("ARB_010");
        ReviewContext ctx = ctxFor(taskId, "纯棉透气运动T恤，七天无理由退换", "GENERAL");
        ctx.setLlmDegraded(true);
        ctx.setLlmDegradeReason("LLM unavailable");

        arbitrateNode.doProcess(ctx);

        // 降级矩阵：低风险且无强化规则命中 → 强化规则守卫下放行
        assertFinalState(taskId, "APPROVED", "RULE", "[Degraded->StrengthenedRule]");
    }

    @Test
    void shouldRouteStrengthenedRuleHitToManualWhenLlmDegraded() throws Exception {
        String taskId = createRunningTask("ARB_011");
        ReviewContext ctx = ctxFor(taskId, "祖传配方包治百病，速效特效", "GENERAL");
        ctx.setLlmDegraded(true);
        ctx.setLlmDegradeReason("LLM unavailable");

        arbitrateNode.doProcess(ctx);

        // 降级矩阵：强化规则命中 → 必须人工，绝不放行
        assertFinalState(taskId, "MANUAL_REVIEW", "RULE", "[Degraded->Manual]");
    }

    // ---------- 夹具与断言工具 ----------

    /** SQL 夹具建任务并领取为 RUNNING(不走摄入 → 不产生派发消息，避免异步消费干扰仲裁断言) */
    private String createRunningTask(String bizId) {
        String taskId = "tsk_arb_" + bizId;
        jdbcTemplate.update(
                "INSERT INTO review_task (task_id, biz_type, biz_id, content_hash, payload_json, status, retry_count, version) "
                        + "VALUES (?, 'PRODUCT', ?, ?, '{}', 'PENDING', 0, 0)",
                taskId, bizId, "hash_" + bizId);
        assertThat(stateMachineService.tryClaimForExecution(taskId, 60)).isPresent();
        return taskId;
    }

    private ReviewContext ctxFor(String taskId, String content, String category) {
        ReviewContext ctx = new ReviewContext();
        ctx.setTaskId(taskId);
        ctx.setTaskVersion(jdbcTemplate.queryForObject(
                "SELECT version FROM review_task WHERE task_id = ?", Integer.class, taskId));
        ctx.setRetryCount(0);
        ctx.setContentHash("hash_" + taskId);
        ctx.setPayload(ReviewPayload.builder()
                .bizType("PRODUCT")
                .bizId(taskId)
                .content(content)
                .category(category)
                .merchantId("M_ARB")
                .build());
        return ctx;
    }

    private LlmGatewayResult llmResult(String decision, double riskScore, double confidence) {
        return LlmGatewayResult.builder()
                .decision(LlmReviewDecision.builder()
                        .decision(decision)
                        .riskScore(riskScore)
                        .confidence(confidence)
                        .violationTags(List.of())
                        .reason("specified test decision")
                        .build())
                .fromCache(false)
                .degraded(false)
                .provider("primary-mock")
                .modelName("sentinel-primary-v1")
                .promptVersion("v1.2")
                .attempts(1)
                .build();
    }

    private void assertFinalState(String taskId, String status, String source, String reasonFragment) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, decision_source, reason FROM review_task WHERE task_id = ?", taskId);
        assertThat(row.get("status")).isEqualTo(status);
        assertThat(row.get("decision_source")).isEqualTo(source);
        assertThat((String) row.get("reason")).contains(reasonFragment);
    }
}
