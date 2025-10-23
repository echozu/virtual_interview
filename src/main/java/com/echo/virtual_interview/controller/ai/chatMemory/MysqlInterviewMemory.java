package com.echo.virtual_interview.controller.ai.chatMemory;

import com.echo.virtual_interview.constant.InterviewPhase;
import com.echo.virtual_interview.constant.TurnCompletionState;
import com.echo.virtual_interview.controller.ai.InterviewAnalysisExpert;
import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.mapper.InterviewSessionsMapper;
import com.echo.virtual_interview.model.dto.interview.InterviewContext;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.echo.virtual_interview.model.entity.InterviewSessions;
import com.echo.virtual_interview.service.IInterviewService;
import com.echo.virtual_interview.service.IInterviewSessionsService;
import com.echo.virtual_interview.service.impl.InterviewPhaseDecisionAndAnalyzerServiceImpl;
import jakarta.annotation.Resource;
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

    private final InterviewPhaseDecisionAndAnalyzerServiceImpl interviewPhaseDecisionAndAnalyzerServiceImpl;
    /**
     * 作为所有“回合后处理”的统一入口，完全异步执行。
     */
    @Override
    public void add(String sessionId, List<Message> messages) {
        // 将所有数据库操作和分析任务打包到一个大的异步流程中
        CompletableFuture.runAsync(() -> {
            InterviewDialogue completedDialogue = null;
            String aiResponse = "";

            // 1. 在内存中先处理消息，准备好数据
            for (Message message : messages) {
                if (message instanceof UserMessage) {
                    completedDialogue = dialogueMapper.findLatestPendingDialogue(sessionId);
                    if (completedDialogue != null) {
                        completedDialogue.setUserMessage(message.getText());
                    }
                } else if (message instanceof AssistantMessage) {
                    aiResponse = message.getText();
                }
            }

            // 2. 确保数据完整，然后执行数据库操作
            if (completedDialogue == null || aiResponse.isEmpty()) {
                log.warn("【回合处理】数据不完整（缺少用户或AI消息），无法继续处理。会话 {}", sessionId);
                return;
            }

            try {
                // 3. 持久化用户回答
                dialogueMapper.updateById(completedDialogue);
                log.info("【回合处理-1】已更新会话 {} 第 {} 轮的用户回答。", sessionId, completedDialogue.getSequence());

                // 4. 持久化新的AI回答（已经是干净的）
                Integer maxSequence = dialogueMapper.getMaxSequence(sessionId);
                InterviewDialogue newAiDialogue = new InterviewDialogue();
                newAiDialogue.setSessionId(sessionId);
                newAiDialogue.setSequence(maxSequence == null ? 1 : maxSequence + 1);
                newAiDialogue.setAiMessage(aiResponse);
                newAiDialogue.setTimestamp(LocalDateTime.now());
                dialogueMapper.insert(newAiDialogue);
                log.info("【回合处理-2】已为会话 {} 创建第 {} 轮的新AI提问。", sessionId, newAiDialogue.getSequence());

                // 5. 触发两个并行的异步分析任务
                final InterviewDialogue finalCompletedDialogue = completedDialogue;
                CompletableFuture<Void> contentAnalysis = CompletableFuture.runAsync(() ->
                        interviewPhaseDecisionAndAnalyzerServiceImpl.performTurnAnalysisAsync(finalCompletedDialogue));

                CompletableFuture<Void> stateAnalysis = CompletableFuture.runAsync(() ->
                        interviewPhaseDecisionAndAnalyzerServiceImpl.performStateAnalysisAsync(finalCompletedDialogue));

                CompletableFuture.allOf(contentAnalysis, stateAnalysis)
                        .thenRun(() -> log.info("【回合处理-3】会话 {} 的所有异步分析任务已派发。", sessionId));

            } catch (Exception e) {
                log.error("【回合处理】在持久化或派发任务时发生错误，会话 {}", sessionId, e);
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
