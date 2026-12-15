package com.sentinelflow.engine.node;

import com.sentinelflow.engine.context.ReviewContext;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import com.yomahub.liteflow.core.NodeBooleanComponent;

@LiteflowComponent("cacheMissNode")
public class CacheMissNode extends NodeBooleanComponent {

    @Override
    public boolean processBoolean() {
        ReviewContext ctx = this.getContextBean(ReviewContext.class);
        return !ctx.isCacheHit();
    }
}
