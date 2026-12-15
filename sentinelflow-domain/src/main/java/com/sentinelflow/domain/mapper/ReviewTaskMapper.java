package com.sentinelflow.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sentinelflow.domain.entity.ReviewTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ReviewTaskMapper extends BaseMapper<ReviewTask> {

    @Select("SELECT * FROM review_task WHERE task_id = #{taskId}")
    ReviewTask findByTaskId(@Param("taskId") String taskId);

    @Select("SELECT * FROM review_task WHERE biz_type = #{bizType} AND biz_id = #{bizId}")
    ReviewTask findByBizKey(@Param("bizType") String bizType, @Param("bizId") String bizId);

    @Update("""
            UPDATE review_task
            SET status = #{toStatus},
                version = version + 1,
                lease_expire_time = #{leaseExpireTime},
                decision_source = COALESCE(#{decisionSource}, decision_source),
                risk_score = COALESCE(#{riskScore}, risk_score),
                reason = COALESCE(#{reason}, reason),
                retry_count = COALESCE(#{retryCount}, retry_count)
            WHERE task_id = #{taskId}
              AND status = #{fromStatus}
              AND version = #{version}
            """)
    int casTransition(@Param("taskId") String taskId,
                      @Param("fromStatus") String fromStatus,
                      @Param("toStatus") String toStatus,
                      @Param("version") Integer version,
                      @Param("leaseExpireTime") LocalDateTime leaseExpireTime,
                      @Param("decisionSource") String decisionSource,
                      @Param("riskScore") BigDecimal riskScore,
                      @Param("reason") String reason,
                      @Param("retryCount") Integer retryCount);

    @Select("""
            SELECT * FROM review_task
            WHERE status = 'RUNNING'
              AND lease_expire_time IS NOT NULL
              AND lease_expire_time < #{now}
            ORDER BY lease_expire_time ASC
            LIMIT #{limit}
            """)
    List<ReviewTask> findExpiredRunningTasks(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("""
            SELECT * FROM review_task
            WHERE status = #{status}
            ORDER BY updated_at DESC
            LIMIT #{limit}
            """)
    List<ReviewTask> findByStatusOrderByUpdatedAtDesc(@Param("status") String status, @Param("limit") int limit);

    @Select("""
            SELECT * FROM review_task
            ORDER BY id DESC
            LIMIT #{limit}
            """)
    List<ReviewTask> findRecentTasks(@Param("limit") int limit);
}
