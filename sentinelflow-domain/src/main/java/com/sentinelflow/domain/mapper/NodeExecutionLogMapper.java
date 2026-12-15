package com.sentinelflow.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sentinelflow.domain.entity.NodeExecutionLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface NodeExecutionLogMapper extends BaseMapper<NodeExecutionLog> {

    @Select("SELECT * FROM node_execution_log WHERE task_id = #{taskId} AND node_id = #{nodeId}")
    NodeExecutionLog findByTaskIdAndNodeId(@Param("taskId") String taskId, @Param("nodeId") String nodeId);

    @Select("SELECT * FROM node_execution_log WHERE task_id = #{taskId} ORDER BY id ASC")
    List<NodeExecutionLog> findByTaskIdOrderByIdAsc(@Param("taskId") String taskId);

    @Update("""
            UPDATE node_execution_log
            SET node_status = #{nodeStatus},
                input_json = #{inputJson},
                output_json = #{outputJson},
                cost_ms = #{costMs},
                error_msg = #{errorMsg},
                trace_id = #{traceId}
            WHERE task_id = #{taskId}
              AND node_id = #{nodeId}
            """)
    int updateByTaskIdAndNodeId(@Param("taskId") String taskId,
                                @Param("nodeId") String nodeId,
                                @Param("nodeStatus") String nodeStatus,
                                @Param("inputJson") String inputJson,
                                @Param("outputJson") String outputJson,
                                @Param("costMs") Integer costMs,
                                @Param("errorMsg") String errorMsg,
                                @Param("traceId") String traceId);
}
