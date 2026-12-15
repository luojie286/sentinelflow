package com.sentinelflow.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sentinelflow.domain.entity.LlmAuditLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface LlmAuditLogMapper extends BaseMapper<LlmAuditLog> {

    @Select("SELECT * FROM llm_audit_log WHERE task_id = #{taskId} ORDER BY id ASC")
    List<LlmAuditLog> findByTaskId(@Param("taskId") String taskId);
}
