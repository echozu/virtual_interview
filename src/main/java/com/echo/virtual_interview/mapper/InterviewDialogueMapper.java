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
     * 查询指定会话在当前阶段的所有对话
     * 注意：由于 dialogue.phase 字段可能未及时更新，改为查询当前会话的最新对话
     * 按 sequence 降序排列，取前 N 条（N 取决于当前阶段的轮数）
     */
    @Select("""
        SELECT d.* FROM interview_dialogue d
        INNER JOIN interview_sessions s ON d.session_id = s.id
        WHERE d.session_id = #{sessionId}
        AND d.user_message IS NOT NULL
        ORDER BY d.sequence DESC
        LIMIT 5
    """)
    List<InterviewDialogue> selectDialoguesByPhase(@Param("sessionId") String sessionId, @Param("name") String name);
}
