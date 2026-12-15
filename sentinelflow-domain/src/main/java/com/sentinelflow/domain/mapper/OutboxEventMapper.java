package com.sentinelflow.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sentinelflow.domain.entity.OutboxEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    @Select("""
            SELECT * FROM outbox_event
            WHERE status = 'NEW'
              AND next_retry_time <= #{now}
            ORDER BY next_retry_time ASC, id ASC
            LIMIT #{limit}
            """)
    List<OutboxEvent> findPendingEvents(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("UPDATE outbox_event SET status = 'SENT' WHERE event_id = #{eventId} AND status = 'NEW'")
    int markSent(@Param("eventId") String eventId);

    @Update("""
            UPDATE outbox_event
            SET retry_count = #{retryCount},
                next_retry_time = #{nextRetryTime}
            WHERE event_id = #{eventId} AND status = 'NEW'
            """)
    int markRetry(@Param("eventId") String eventId,
                  @Param("retryCount") int retryCount,
                  @Param("nextRetryTime") LocalDateTime nextRetryTime);

    @Update("UPDATE outbox_event SET status = 'DEAD', retry_count = #{retryCount} WHERE event_id = #{eventId}")
    int markDead(@Param("eventId") String eventId, @Param("retryCount") int retryCount);
}
