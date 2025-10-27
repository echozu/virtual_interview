package com.echo.virtual_interview.mapper;

import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.*;

import java.util.List;

/**
 * <p>
 * 存储面试过程中的每一轮对话及初步分析 Mapper 接口
 * </p>
 *
 * @author echo
 * @since 2025-06-20
 */
public interface InterviewDialogueMapper extends BaseMapper<InterviewDialogue> {

    @Select("""
        SELECT * FROM interview_dialogue
        WHERE session_id = #{sessionId}
        ORDER BY sequence DESC
        LIMIT #{limit}
    """)
    List<InterviewDialogue> selectLastNMessages(@Param("sessionId") String sessionId, @Param("limit") int limit);

    @Select("""
        SELECT COALESCE(MAX(sequence), 0) FROM interview_dialogue WHERE session_id = #{sessionId}
    """)
    int getMaxSequence(@Param("sessionId") String sessionId);

    @Delete("""
        DELETE FROM interview_dialogue WHERE session_id = #{sessionId}
    """)
    void deleteBySessionId(@Param("sessionId") String sessionId);

    /**
     * 查找指定会话中最新的一条等待用户回答的对话记录
     * (即 user_message 为 NULL 的记录)
     * @param sessionId 会话ID
     * @return InterviewDialogue 实体
     */
    @Select("SELECT * FROM interview_dialogue WHERE session_id = #{sessionId} AND user_message IS NULL ORDER BY sequence DESC LIMIT 1")
    InterviewDialogue findLatestPendingDialogue(@Param("sessionId") String sessionId);

    int countTurnsInPhase(@Param("sessionId") String sessionId, @Param("phase") String phase);

    void updateLatestDialoguePhase(@Param("sessionId") String sessionId, @Param("name") String name);

    /**
     * 查询指定会话的最新对话记录用于阶段意图分析
     * 
     * 设计说明：
     * 1. 由于 dialogue.phase 字段存在异步更新延迟，直接按phase过滤可能获取不到完整数据
     * 2. 因此查询最新的5条完整对话（包含用户回答的），这些对话可能跨越多个阶段
     * 3. 在提示词构建时，会为每条对话标注其phase信息，让AI识别并只关注目标阶段的对话
     * 4. 取5条是为了在phase延迟更新的情况下，依然能覆盖到当前阶段的对话记录
     * 
     * @param sessionId 会话ID
     * @param name 目标阶段名称（当前未使用，保留参数以便未来优化）
     * @return 最新的5条完整对话记录（降序），调用方需要反转为正序
     */
    @Select("""
        SELECT d.* FROM interview_dialogue d
        INNER JOIN interview_sessions s ON d.session_id = s.id
        WHERE d.session_id = #{sessionId}
        AND d.sequence != 0  -- 排除初始系统消息（无候选人回答的轮次）
        AND d.user_message IS NOT NULL
        ORDER BY d.sequence DESC
        LIMIT 5
    """)
    List<InterviewDialogue> selectDialoguesByPhase(@Param("sessionId") String sessionId, @Param("name") String name);
}
