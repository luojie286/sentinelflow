package com.sentinelflow.engine.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.NodeExecutionLog;
import com.sentinelflow.domain.enums.NodeStatus;
import com.sentinelflow.domain.service.NodeSnapshotService;
import com.sentinelflow.domain.util.TraceContext;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.llm.exception.RateLimitExceededException;
import com.yomahub.liteflow.core.NodeComponent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Template base class for checkpointed LiteFlow nodes.
 * Before executing a node, inspects node_execution_log for an already SUCCEEDED/DEGRADED
 * snapshot for (taskId, nodeId). If found, restores output into ReviewContext and skips
 * re-execution — guaranteeing crash/retry recovery never repeats expensive LLM calls.
 */
@Slf4j
public abstract class AbstractCheckpointedNode extends NodeComponent {

    @Autowired
    protected NodeSnapshotService nodeSnapshotService;

    @Autowired
    protected ObjectMapper objectMapper;

    @Override
    public void process() throws Exception {
        TraceContext.syncMdcFromTtl();
        ReviewContext ctx = this.getContextBean(ReviewContext.class);
        String taskId = ctx.getTaskId();
        String nodeId = this.getNodeId();

        NodeExecutionLog snapshot = nodeSnapshotService.findSnapshot(taskId, nodeId);
        if (snapshot != null && (NodeStatus.SUCCEEDED.name().equals(snapshot.getNodeStatus())
                || NodeStatus.DEGRADED.name().equals(snapshot.getNodeStatus()))) {
            log.info("Checkpoint hit — restoring node output without re-execution: taskId={}, nodeId={}, status={}",
                    taskId, nodeId, snapshot.getNodeStatus());
            restoreFromSnapshot(ctx, snapshot.getOutputJson());
            return;
        }

        long start = System.currentTimeMillis();
        Object inputSnapshot = buildInputSnapshot(ctx);
        try {
            Object outputSnapshot = doProcess(ctx);
            int costMs = (int) (System.currentTimeMillis() - start);
            NodeStatus finalNodeStatus = resolveNodeStatus(ctx);
            nodeSnapshotService.saveSnapshot(
                    taskId,
                    nodeId,
                    finalNodeStatus,
                    inputSnapshot,
                    outputSnapshot,
                    costMs,
                    resolveNodeNote(ctx)
            );
        } catch (RateLimitExceededException rle) {
            // Transient cluster quota limit: do not permanently mark failed, let MQ consumer delay-retry
            log.warn("Node hit transient rate limit (will retry via MQ delay): taskId={}, nodeId={}", taskId, nodeId);
            throw rle;
        } catch (Exception ex) {
            int costMs = (int) (System.currentTimeMillis() - start);
            nodeSnapshotService.saveSnapshot(
                    taskId,
                    nodeId,
                    NodeStatus.FAILED,
                    inputSnapshot,
                    null,
                    costMs,
                    ex.getMessage()
            );
            throw ex;
        }
    }

    protected abstract Object doProcess(ReviewContext ctx) throws Exception;

    protected abstract void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception;

    protected Object buildInputSnapshot(ReviewContext ctx) {
        return java.util.Map.of("taskId", ctx.getTaskId(), "nodeId", this.getNodeId());
    }

    protected NodeStatus resolveNodeStatus(ReviewContext ctx) {
        return NodeStatus.SUCCEEDED;
    }

    protected String resolveNodeNote(ReviewContext ctx) {
        return null;
    }
}
