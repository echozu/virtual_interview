package com.echo.virtual_interview.controller.ai.chatMemory;

import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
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
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class MysqlInterviewMemory implements ChatMemory {


    private final InterviewDialogueMapper dialogueMapper;

    /**
     * 【已修改】恢复此方法的核心功能。
     * Spring AI 的 MessageChatMemoryAdvisor 在每次对话结束后会调用此方法，
     * 传入本次的 UserMessage 和 AssistantMessage，由我们负责持久化。
     */
    @Override
    public void add(String sessionId, List<Message> messages) {
        log.info("ChatMemory.add 开始为会话 {} 持久化 {} 条新消息。", sessionId, messages.size());

        for (Message message : messages) {
            if (message instanceof UserMessage) {
                // 当收到 UserMessage 时，我们找到上一条待处理的 AI 消息，并更新它的 user_message 字段
                InterviewDialogue pendingDialogue = dialogueMapper.findLatestPendingDialogue(sessionId);
                if (pendingDialogue != null) {
                    // todo: 这里getcontent改为gettext
                    pendingDialogue.setUserMessage(message.getText());
                    dialogueMapper.updateById(pendingDialogue);
                    log.info("已通过 ChatMemory.add 更新会话 {} 第 {} 轮的用户回答。", sessionId, pendingDialogue.getSequence());
                } else {
                    log.warn("ChatMemory.add 收到用户消息，但没有找到待处理的 AI 提问，可能流程已开始或出现异常。");
                }
            } else if (message instanceof AssistantMessage) {
                // 当收到 AssistantMessage 时，我们创建一条新的对话记录
                Integer maxSequence = dialogueMapper.getMaxSequence(sessionId);
                InterviewDialogue newDialogue = new InterviewDialogue();
                newDialogue.setSessionId(sessionId);
                newDialogue.setSequence(maxSequence == null ? 1 : maxSequence + 1);
                newDialogue.setAiMessage(message.getText());
                // 注意：这里的 phase 需要从别处获取，或者在 `interviewProcess` 中统一更新。
                newDialogue.setTimestamp(LocalDateTime.now());
                dialogueMapper.insert(newDialogue);
                log.info("已通过 ChatMemory.add 为会话 {} 创建了第 {} 轮的新 AI 提问。", sessionId, newDialogue.getSequence());
            }
        }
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
