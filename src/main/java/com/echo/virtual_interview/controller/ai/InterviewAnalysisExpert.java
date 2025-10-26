package com.echo.virtual_interview.controller.ai;

import com.echo.virtual_interview.constant.InterviewPhase;
import com.echo.virtual_interview.constant.TurnCompletionState;
import com.echo.virtual_interview.controller.ai.advisor.MyLoggerAdvisor;
import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.model.dto.interview.TurnAnalysisResponse;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Component
@Slf4j
public class InterviewAnalysisExpert {

    private final ChatClient chatClient;

    @Resource
    private InterviewDialogueMapper dialogueMapper;
    
    @Resource
    private ObjectMapper objectMapper; // 用于手动解析 JSON

    @Qualifier("RagCloudAdvisor")
    private final Advisor ragCloudAdvisor; // 添加讯飞的知识库

    /**
     * 初始化 通用的ChatClient
     *
     * @param xunFeiChatModel
     */
    public InterviewAnalysisExpert(ChatModel xunFeiChatModel, Advisor ragCloudAdvisor) {
        this.ragCloudAdvisor = ragCloudAdvisor;
        this.chatClient = ChatClient.builder(xunFeiChatModel)
//                .defaultSystem(SYSTEM_PROMPT)  // 这里先不需要基础的聊天提示词，后面的client自己加即可
                .defaultAdvisors(
                        // 自定义日志 Advisor
                        new MyLoggerAdvisor()
                        // 增强advisor（即再读一次，耗费token和时间，但更准确）
//                        ,new ReReadingAdvisor()
                )

                .build();
    }

    /**
     * 异步执行对单轮对话的AI分析，并将结构化的结果（分数、建议、分析）更新回数据库。
     * 使用 CompletableFuture.runAsync() 确保此操作在后台线程池中运行，不会阻塞主流程。
     *
     * @param completedDialogue 已经包含AI提问和用户回答的完整对话实体
     */
    public void performTurnAnalysisAsync(final InterviewDialogue completedDialogue) {
        CompletableFuture.runAsync(() -> {
            try {
                log.info("启动对会话 {} 第 {} 轮的异步分析...", completedDialogue.getSessionId(), completedDialogue.getSequence());

                // 1. 构建分析专用的提示词
                String analysisPrompt = buildTurnAnalysisPrompt(
                        completedDialogue.getAiMessage(),
                        completedDialogue.getUserMessage()
                );

                // 2. 调用AI获取结构化的分析结果
                // 使用 .entity() 方法让 Spring AI 自动将返回的 JSON 转换为 TurnAnalysisResponse 对象
                TurnAnalysisResponse analysisResponse = aiInterviewWithDialogue(analysisPrompt);

                // 3. 将分析结果的各个部分更新到数据库实体
                completedDialogue.setTurnScore(analysisResponse.turnScore());
                completedDialogue.setTurnSuggestion(analysisResponse.turnSuggestion());
                completedDialogue.setTurnAnalysis(analysisResponse.turnAnalysis());

                int updatedRows = dialogueMapper.updateById(completedDialogue);

                if (updatedRows > 0) {
                    log.info("成功完成并保存了会话 {} 第 {} 轮的结构化分析。", completedDialogue.getSessionId(), completedDialogue.getSequence());
                } else {
                    log.warn("更新会话 {} 第 {} 轮的分析结果失败，可能记录已被删除。", completedDialogue.getSessionId(), completedDialogue.getSequence());
                }

            } catch (Exception e) {
                // 异常可能包括AI调用失败、JSON解析失败等
                log.error("在对会话 {} 第 {} 轮进行异步分析时发生错误: {}", completedDialogue.getSessionId(), completedDialogue.getSequence(), e.getMessage(), e);
            }
        });
    }


    /**
     * 构建用于单轮对话分析的AI提示词，要求AI以结构化的JSON格式返回结果。
     *
     * @param question 面试官提出的问题
     * @param answer   候选人的回答
     * @return 构造好的完整提示词
     */
    private String buildTurnAnalysisPrompt(String question, String answer) {
        return String.format("""
                # 角色
                你是一位专业的面试分析AI助手。
                
                # 核心任务
                根据面试官的问题和候选人的回答，进行客观、简洁、深入的分析。你的分析需要基于以下维度：
                - **回答相关性**: 回答是否直接命中了问题的核心？
                - **技术深度/逻辑性**: 回答是否展现了足够的技术深度（技术问题）或清晰的逻辑思维（行为问题）？
                - **结构与清晰度**: 回答的组织结构是否清晰，语言表达是否流畅？
                - **亮点与不足**: 回答中有哪些突出的亮点或明显的不足？
                
                # 分析对象
                - **面试官提问**: "%s"
                - **候选人回答**: "%s"
                
                # 在输出中，各名称代表的含义是：
                  - **turnScore**：(int)范围1-100，综合评估候选人本轮表现的分数,
                  - **turnSuggestion**: （String）针对候选人的回答，提出1-2点具体、可执行的改进建议。语言要精炼、有建设性。,
                  - **turnAnalysis**: （String）一段综合分析文本，融合'核心任务'中提到的四个分析维度。先总结亮点，再指出不足。例如：候选人的回答展现了...，但在...方面稍有欠缺。
                """, question, answer);
    }

    // 这个Record的结构与AI返回的JSON完全对应
    public record DecisionResponse(
            TurnCompletionState decision
    ) {
    }

    /**
     * 图分析助手：分析一轮对话并决定下一阶段的状态。
     *
     * @param currentPhase     当前面试阶段
     * @param dialoguesInPhase 当前阶段发生的所有对话
     * @return 结构化的决策结果
     */

    public TurnCompletionState analyzeTurnCompletionState(InterviewPhase currentPhase, List<InterviewDialogue> dialoguesInPhase) {
        String analysisPrompt = buildStateAnalysisPrompt(currentPhase, dialoguesInPhase);

        log.info("启动意图分析，当前阶段: {}, 对话数量: {}", currentPhase, dialoguesInPhase.size());

        try {
            // 先获取原始响应内容，进行清理后再解析
            String rawResponse = chatClient.prompt()
                    .user(analysisPrompt)
                    .call()
                    .content();
            
            log.debug("AI 原始响应: {}", rawResponse);
            
            // 清理响应内容：移除 markdown 标记、多余的引号等
            String cleanedJson = cleanJsonResponse(rawResponse);
            log.debug("清理后的 JSON: {}", cleanedJson);
            
            // 手动解析 JSON
            DecisionResponse response = objectMapper.readValue(cleanedJson, DecisionResponse.class);
            log.info("意图分析结果: {}", response.decision());
            
            return response.decision();
            
        } catch (Exception e) {
            log.error("意图分析失败，当前阶段: {}, 错误: {}", currentPhase, e.getMessage(), e);
            // 返回 null，让调用方使用兜底策略
            return null;
        }
    }
    
    /**
     * 清理 AI 返回的 JSON 响应，移除常见的格式问题
     */
    private String cleanJsonResponse(String rawResponse) {
        if (rawResponse == null || rawResponse.trim().isEmpty()) {
            return "{}";
        }
        
        String cleaned = rawResponse.trim();
        
        // 移除 markdown 代码块标记
        cleaned = cleaned.replaceAll("```json\\s*", "");
        cleaned = cleaned.replaceAll("```\\s*", "");
        
        // 查找第一个 { 和最后一个 }
        int firstBrace = cleaned.indexOf('{');
        int lastBrace = cleaned.lastIndexOf('}');
        
        if (firstBrace != -1 && lastBrace != -1 && lastBrace > firstBrace) {
            cleaned = cleaned.substring(firstBrace, lastBrace + 1);
        }
        
        // 修复常见的引号问题：如果 decision 的值被多层引号包裹
        // 例如: "decision": "'COMPLETED_MOVE_ON'" 或 "decision": "\"COMPLETED_MOVE_ON\""
        cleaned = cleaned.replaceAll("\"decision\"\\s*:\\s*['\"]([A-Z_]+)['\"]", "\"decision\":\"$1\"");
        
        return cleaned;
    }

    /**
     * 为意图分析助手构建专用的、上下文感知的Prompt。
     */
    private String buildStateAnalysisPrompt(InterviewPhase currentPhase, List<InterviewDialogue> dialoguesInPhase) {
        // 将当前阶段的对话历史格式化为易于AI阅读的文本
        String phaseHistory;
        if (dialoguesInPhase == null || dialoguesInPhase.isEmpty()) {
            phaseHistory = "(暂无对话记录)";
            log.warn("构建意图分析 Prompt 时，对话列表为空，阶段: {}", currentPhase);
        } else {
            phaseHistory = dialoguesInPhase.stream()
                    .filter(d -> d.getAiMessage() != null && d.getUserMessage() != null) // 过滤不完整的对话
                    .map(d -> String.format("面试官提问: \"%s\"\n候选人回答: \"%s\"", 
                            d.getAiMessage(), d.getUserMessage()))
                    .collect(Collectors.joining("\n---\n"));
            
            if (phaseHistory.trim().isEmpty()) {
                phaseHistory = "(对话记录不完整，无法分析)";
                log.warn("构建意图分析 Prompt 时，所有对话都不完整，阶段: {}", currentPhase);
            }
        }

        InterviewPhase nextPhase = currentPhase.next(); // 获取理论上的下一个阶段

        return String.format("""
                            # 角色
                            你是一个专业的面试流程分析AI。你的任务是根据面试官和候选人在【特定面试阶段】的对话，判断当前话题是否已经充分讨论完毕。
                
                            # 上下文
                            - 当前面试阶段: `%s`
                            - 如果此阶段结束，将进入: `%s`
                
                            # 分析目标
                            仔细阅读以下在【%s】阶段发生的对话历史：
                            ```
                            %s
                            ```
                
                            # 决策规则
                            1.  如果候选人的回答**清晰、详实**，并且已经**充分回应**了面试官的问题，展现了足够的深度，那么当前话题可以结束了。
                            2.  如果候选人的回答虽然相关，但**比较浅显**，或者面试官的追问刚刚开始，话题仍有深挖空间，那么当前话题应该继续。
                            3.  如果候选人的回答**完全不相关、混乱、或无效**，那么面试官必须在当前阶段内重复或澄清问题。
                
                            # 输出格式
                            你的回答**必须**是一个严格的JSON对象。
                            这个JSON对象必须只有一个名为 `decision` 的键。
                            `decision` 键的值**必须**是以下三个字符串之一：
                            
                            - `COMPLETED_MOVE_ON`
                            - `CONTINUE_CURRENT_TOPIC`
                            - `INVALID_ANSWER_REPEAT_QUESTION`
                            
                            **正确输出示例**:
                            ```json
                            {
                              "decision": "COMPLETED_MOVE_ON"
                            }
                            ```
                            
                            **绝对不允许**在JSON对象之外包含任何其他文字、解释或markdown标记。你的整个回复必须是这个JSON对象本身。
                            """, currentPhase, nextPhase, currentPhase, phaseHistory);
    }

    public TurnAnalysisResponse aiInterviewWithDialogue(String analysisPrompt) {
        return this.chatClient
                .prompt()
                .user(analysisPrompt)
                .call()
                .entity(TurnAnalysisResponse.class);
    }


}
