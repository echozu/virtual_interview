package com.echo.virtual_interview.controller.ai.chatMemory;

import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.mapper.InterviewSessionsMapper;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.echo.virtual_interview.model.entity.InterviewSessions;
import com.echo.virtual_interview.service.impl.InterviewPhaseDecisionAndAnalyzerServiceImpl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
@Slf4j
@Component
@RequiredArgsConstructor
public class MysqlInterviewMemory implements ChatMemory {
    private final InterviewDialogueMapper dialogueMapper;
    private final InterviewSessionsMapper sessionsMapper;
    private final InterviewPhaseDecisionAndAnalyzerServiceImpl interviewPhaseDecisionAndAnalyzerServiceImpl;
    /**
     * 【最终优化版】作为所有“回合后处理”的统一入口，完全异步执行。
     * 此方法现在可以正确、独立地处理 User 和 Assistant 消息。
     */
    @Override
    public void add(String sessionId, List<Message> messages) {
        // 将所有数据库操作和分析任务打包到一个大的异步流程中，以确保不阻塞调用者
        CompletableFuture.runAsync(() -> {
            log.info("【回合处理】异步任务启动，为会话 {} 处理 {} 条新消息。", sessionId, messages.size());
            for (Message message : messages) {
                try {
                    if (message instanceof UserMessage) {
                        // 【处理用户消息】
                        // 1. 查找上一轮由AI发出的、等待用户回答的对话记录
                        InterviewDialogue pendingDialogue = dialogueMapper.findLatestPendingDialogue(sessionId);
                        if (pendingDialogue != null) {
                            // 2. 将用户的回答更新到这条记录中，使之成为一个"已完成"的回合
                            pendingDialogue.setUserMessage(message.getText());
                            pendingDialogue.setTimestamp(LocalDateTime.now()); // 更新时间戳
                            
                            // 【修复】设置当前对话的阶段
                            InterviewSessions session = sessionsMapper.selectById(sessionId);
                            if (session != null && session.getPhase() != null) {
                                pendingDialogue.setPhase(session.getPhase());
                            }
                            
                            int updateResult = dialogueMapper.updateById(pendingDialogue);
                            
                            if (updateResult > 0) {
                                log.info("【回合处理-1】已更新会话 {} 第 {} 轮的用户回答，阶段: {}。", 
                                        sessionId, pendingDialogue.getSequence(), pendingDialogue.getPhase());
                                
                                // 3. 【核心】既然这一轮对话已完整，触发两个并行的异步分析任务
                                // 内容分析：立即触发（分析当前这一轮的质量）
                                log.info("【回合处理-2】为会话 {} 第 {} 轮派发内容分析任务。", sessionId, pendingDialogue.getSequence());
                                interviewPhaseDecisionAndAnalyzerServiceImpl.performTurnAnalysisAsync(pendingDialogue);
                                
                                // 状态决策分析：延迟100ms触发，确保数据库事务已提交
                                log.info("【回合处理-3】为会话 {} 延迟派发状态决策任务（确保数据就绪）。", sessionId);
                                CompletableFuture.delayedExecutor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                                        .execute(() -> {
                                            try {
                                                interviewPhaseDecisionAndAnalyzerServiceImpl.performStateAnalysisAsync(pendingDialogue);
                                            } catch (Exception e) {
                                                log.error("【回合处理】延迟的状态决策任务执行失败，会话 {}", sessionId, e);
                                            }
                                        });
                            } else {
                                log.error("【回合处理】更新用户回答失败，会话 {} 第 {} 轮", sessionId, pendingDialogue.getSequence());
                            }

                        } else {
                            log.warn("【回合处理】收到用户消息，但没有找到待处理的 AI 提问。会话 {}", sessionId);
                        }
                    } else if (message instanceof AssistantMessage) {
                        // 创建并插入一条新的AI提问记录
                        Integer maxSequence = dialogueMapper.getMaxSequence(sessionId);
                        InterviewDialogue newAiDialogue = new InterviewDialogue();
                        newAiDialogue.setSessionId(sessionId);
                        newAiDialogue.setSequence(maxSequence == null ? 1 : maxSequence + 1);
                        newAiDialogue.setAiMessage(message.getText()); // 存储干净的回复
                        newAiDialogue.setTimestamp(LocalDateTime.now());
                        
                        // 【修复】设置当前对话的阶段
                        InterviewSessions session = sessionsMapper.selectById(sessionId);
                        if (session != null && session.getPhase() != null) {
                            newAiDialogue.setPhase(session.getPhase());
                        }
                        
                        dialogueMapper.insert(newAiDialogue);
                        log.info("【回合处理-3】已为会话 {} 创建第 {} 轮的新AI提问，阶段: {}。", 
                                sessionId, newAiDialogue.getSequence(), newAiDialogue.getPhase());
                    }
                } catch (Exception e) {
                    log.error("【回合处理】在处理消息时发生严重错误, SessionID: {}, 消息类型: {}",
                            sessionId, message.getClass().getSimpleName(), e);
                }
            }
        }).exceptionally(ex -> {
            log.error("【回合处理】顶级异步任务启动失败，会话 {}", sessionId, ex);
            return null;
        });
    }
    /**
     * 继续从数据库中读取历史记录。
     */
    @Override
    public List<Message> get(String sessionId, int lastN) {
        List<Message> messages = dialogueMapper.selectLastNMessages(sessionId, lastN).stream()
                .sorted(Comparator.comparingInt(InterviewDialogue::getSequence))
                .flatMap(d -> {
                    List<Message> result = new ArrayList<>();
                    if (d.getUserMessage() != null) {
                        result.add(new UserMessage(d.getUserMessage()));
                    }
                    if (d.getAiMessage() != null) {
                        result.add(new AssistantMessage(d.getAiMessage()));
                    }
                    return result.stream();
                })
                .collect(Collectors.toList());
        log.info("历史记忆："+messages.toString());
        return messages;
    }

    /**
     * 用于清除会话历史。
     */
    @Override
    public void clear(String sessionId) {
        dialogueMapper.deleteBySessionId(sessionId);
    }


}
