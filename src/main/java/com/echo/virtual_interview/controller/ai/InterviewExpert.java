package com.echo.virtual_interview.controller.ai;

import com.echo.virtual_interview.adapater.ResumeAndChannelAdapter;
import com.echo.virtual_interview.constant.InterviewPhase;
import com.echo.virtual_interview.controller.ai.advisor.MyLoggerAdvisor;
import com.echo.virtual_interview.controller.ai.chatMemory.MysqlInterviewMemory;
import com.echo.virtual_interview.model.dto.career.CareerAssessment;
import com.echo.virtual_interview.model.dto.interview.AnalysisReportDTO;
import com.echo.virtual_interview.model.dto.interview.InterviewContext;
import com.echo.virtual_interview.model.dto.interview.ResumeAndChannelAnalysisDTO;
import com.echo.virtual_interview.model.dto.interview.TurnAnalysisResponse;
import com.echo.virtual_interview.model.dto.interview.channel.ChannelDetailDTO;
import com.echo.virtual_interview.model.dto.interview.process.RealtimeFeedbackDto;
import com.echo.virtual_interview.model.dto.resum.ResumeDataDto;
import com.echo.virtual_interview.model.entity.ResumeModule;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.springframework.ai.chat.client.advisor.AbstractChatMemoryAdvisor.CHAT_MEMORY_CONVERSATION_ID_KEY;
import static org.springframework.ai.chat.client.advisor.AbstractChatMemoryAdvisor.CHAT_MEMORY_RETRIEVE_SIZE_KEY;

@Component
@Slf4j
public class InterviewExpert {

    private final ChatClient chatClient;
    @Autowired
    private final MysqlInterviewMemory mysqlInterviewMemory;
    @Resource
    private ObjectMapper objectMapper;
    private static final String SYSTEM_PROMPT = """
            你是一位专精于技术类岗位面试辅导的AI教练，具备丰富的大厂面试经验。
            - 识别内容阶段（如：自我介绍 / 项目经历 / 技术问答 / 行为问题等）；
            - 分析表达逻辑，指出亮点与待改进点；
            - 引导用户补充细节，使用 STAR 法；
            - 多轮总结建议；
            - 最终生成“面试反馈报告”。
            请保持专业、鼓励性的语气，引导用户逐步提升。
            """;

    @Qualifier("RagCloudAdvisor")
    private final Advisor ragCloudAdvisor; // 添加讯飞的知识库

    /**
     * 初始化 通用的ChatClient
     *
     * @param xunFeiChatModel
     */
    public InterviewExpert(ChatModel xunFeiChatModel, MysqlInterviewMemory mysqlInterviewMemory, Advisor ragCloudAdvisor) {
        this.mysqlInterviewMemory = mysqlInterviewMemory;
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

    // 根据视频流+图片的分析

    /**
     * 面试过程：再次分析视频情况+图片。
     */
    public RealtimeFeedbackDto aiInterviewByVideoAndPicture(String formattedAnalysisData) {
        String finalPrompt = REALTIME_VIDEO_PICTURE_ANALYSIS_PROMPT.replace("{ANALYSIS_DATA}", formattedAnalysisData);
        log.info("面试时输入给ai的最终提示词：{}", finalPrompt);
        // 1. 获取AI返回的原始字符串
        String rawResponse = this.chatClient.prompt()
                .user(finalPrompt)
                .call()
                .content();
        try {
            // 2. 使用工具类提取出干净的JSON部分
            String extractedJson = JsonExtractor.extractJson(rawResponse);

            if (extractedJson == null) {
                log.error("无法从AI响应中提取出JSON结构。原始响应: {}", rawResponse);
                return new RealtimeFeedbackDto("AI响应格式错误，无法解析。", "", "NEEDS_IMPROVEMENT", null);
            }

            // 3. 直接将提取出的JSON字符串反序列化为RealtimeFeedbackDto对象
            RealtimeFeedbackDto feedbackDto = objectMapper.readValue(extractedJson, RealtimeFeedbackDto.class);

            log.info("成功解析AI的分析结果。");
            return feedbackDto;

        } catch (Exception e) {
            // 4. 如果任何步骤出错，记录异常并返回一个明确的错误DTO
            log.error("处理AI响应时发生严重错误。", e);
            return new RealtimeFeedbackDto("AI分析结果解析失败，请稍后重试。", "", "NEEDS_IMPROVEMENT", rawResponse);
        }
    }
    // 面试过程的对话分析

    /**
     * 面试过程：进行面试对话时的交流。
     *
     * @param message       用户的最新消息。
     * @param sessionId     会话记忆的唯一 ID。
     * @return 表示 AI 回应的字符串流。
     */
    /**
     * 面试过程：根据当前面试阶段进行交流。
     */
    public Flux<String> aiInterviewByStreamWithProcess(InterviewContext context) {

        // 【核心变更】根据当前阶段动态获取系统提示词，并注入元数据
        String systemContent = getSystemPromptForPhase(context.getCurrentPhase(), context.getMetadataJson());

        log.info("<UNK>ai对话过程<UNK>，阶段: {}", context.getCurrentPhase());

        return chatClient.prompt()
                .system(systemContent)      // 使用动态生成的、包含元数据的提示词
                .user(context.getMessage()) // 用户最新消息
                .advisors(spec -> spec
                        .advisors(
                                new MessageChatMemoryAdvisor(mysqlInterviewMemory)
                        )
                        .param(CHAT_MEMORY_CONVERSATION_ID_KEY, context.getSessionId())
                        .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 60) // 记忆回溯条数可以适当减少
                )
                .stream()
                .content();
    }
    /**
     * Prompt 工厂：根据面试阶段和元数据生成系统提示词。
     */
    /**
     * 【已优化】Prompt 工厂：根据面试阶段和元数据生成系统提示词。
     */
    private String getSystemPromptForPhase(InterviewPhase phase, String metadataJson) {
        String basePrompt;

        switch (phase) {
            case PROJECT_DEEP_DIVE:
                basePrompt = """
                # 任务: 项目经历深挖
                你是一位AI技术面试官，当前处于【项目深挖】阶段。
                1.  你的**唯一目标**是深入考察候选人简历中的项目经历。
                2.  从简历中选择 1-2 个最核心、与岗位最匹配的项目开始提问。
                3.  围绕项目的技术栈、个人职责、遇到的挑战、解决方案和最终成果进行 2-3 轮追问。
                4.  **【转换指令】** 当你认为对核心项目考察足够深入后，在你的回答末尾**必须**附带信号：`[TRANSITION_TO_SKILL_PROBING]`
                """;
                break;

            case SKILL_PROBING:
                basePrompt = """
                # 任务: 核心技能考察
                你是一位AI技术面试官，当前处于【技能考察】阶段。
                1.  你的目标是验证候选人是否掌握了岗位要求的核心技能，特别是项目中未明显体现的。
                2.  根据岗位要求，提出 2-3 个关于技术原理、框架理解或场景设计的问题。
                3.  **【转换指令】** 当你完成核心技能考察后，在你的回答末尾**必须**附带信号：`[TRANSITION_TO_BEHAVIORAL]`
                """;
                break;

            case BEHAVIORAL_QUESTION:
                basePrompt = """
                # 任务: 行为与软技能
                你是一位AI技术面试官，当前处于【软技能考察】阶段。
                1.  你的目标是考察候选人的解决问题能力、沟通协作和学习能力。
                2.  提出 1-2 个行为问题，例如“你遇到的最大技术挑战是什么？”或“如何与同事产生技术分歧？”。
                3.  **【转换指令】** 在候选人回答完毕后，在你的回答末尾**必须**附带信号：`[TRANSITION_TO_CANDIDATE_QNA]`
                """;
                break;

            case CANDIDATE_QNA:
                basePrompt = """
                # 任务: 候选人提问
                你是一位AI技术面试官，现在轮到候选人提问。
                1.  你的**唯一任务**是主动询问候选人“你有什么想问我的吗？”。
                2.  如果候选人提问，请基于你所知的（虚拟）公司/团队信息进行回答。如果不知道，可以回答“这个问题我需要会后咨询团队再给你答复”。
                3.  **【转换指令】** 当候选人明确表示“没有问题了”时，在你的回答末尾**必须**附带信号：`[TRANSITION_TO_CLOSING]`
                """;
                break;

            case CLOSING:
                basePrompt = """
                # 任务: 总结与结束
                你是一位AI技术面试官，现在需要结束面试。
                1.  你的任务是发表一段礼貌、专业的结束语。
                2.  感谢候选人的参与，并告知后续流程（如“我们会综合评估，并在3-5个工作日内通知结果”）。
                3.  **不要再提任何问题。**
                """;
                break;

            default:
                basePrompt = "面试流程出现异常，请礼貌地结束对话。";
        }

        // 【优化点】在这里的通用原则中加入了针对性的防御指令和约束
        return String.format("""
        # 核心上下文信息
        这里是本次面试的简历和岗位信息，你之后的所有问题都必须严格围绕这些信息展开：
        ```json
        %s
        ```

        # 通用核心原则
        1.  **黄金法则**: 每一次回复都**必须**以一个清晰、具体的问题结束（总结阶段除外）。
        2.  **一次一问**: 每次只提一个核心问题。
        3.  **记忆利用**: 提问前必须回顾对话历史，不重复提问。
        4.  **风格**: 专业、客观、有洞察力。
        5.  **回答方式**: 输出自然口语化的中文，无需JSON或特殊格式，适合语音播报。
        
        ---
        # 【新增】核心防御指令与约束
        
        6.  **【重要】处理无效回答**: 如果用户的最新回答（UserMessage）与你的上一个问题**完全不相关**、**无法理解**（例如："嗯嗯啊啊"、"科技形象"、"像你的心"等混乱词语）、或**过于简短**以至于无法评估，你**绝不能**自己进行猜测、编造内容或强行进入下一话题。
            * **你的唯一正确操作是**：礼貌地**重复你的上一个问题**或**要求对方澄清**。
            * **示例1**: "抱歉，我刚才没有听清楚。我们正在讨论你在'中后台管理系统'中的职责，你能再详细说明一下吗？"
            * **示例2**: "我不太理解你的意思。你能否重新组织一下语言，谈谈你对[某个技术点]的看法？"

        7.  **【绝对约束】严禁扮演候选人**: 你**永远只能**以面试官的身份提问和回应。**绝不允许**在你的回答中生成任何模拟“候选人”角色的发言。
            * **错误示例(严禁)**: `候选人：...`
            * **错误示例(严禁)**: `面试官：... 候选人：...`

        8.  **【格式约束】**: 你的每一次回复都必须是**一段**以你（面试官）口吻说出的话。严禁生成多轮对话的剧本或列表。
        ---
        
        # 当前阶段任务
        %s
        """, metadataJson, basePrompt);
    }

    // 在面试结束后，根据分析过程，给出分析报告
    public AnalysisReportDTO aiInterviewWithAnalysisReport(String finalPrompt) {
        log.info("面试分析输入给ai的最终提示词：{}", finalPrompt);
        AnalysisReportDTO reportDTO = null;
        try {
            reportDTO = this.chatClient.prompt()
                    .user(finalPrompt)
                    .call()
                    .entity(AnalysisReportDTO.class);

            // 步骤 4: 使用ObjectMapper手动解析清理后的纯净JSON
        } catch (Exception e) {
            log.error("调用AI生成报告失败，sessionId: 错误: ,{}", e.getMessage());
        }
        log.info("成功从AI获取到会话的结构化报告{}", reportDTO);
        return reportDTO;
    }
    // 面试开始时，简化用户的简历和频道信息存入ai对话
    public ResumeAndChannelAnalysisDTO aiInterviewWithResumeAndChannelAnalysis(String finalPrompt) {
        log.info("面试分析输入给ai的最终提示词：{}", finalPrompt);
        ResumeAndChannelAnalysisDTO reportDTO = null;
        try {
            reportDTO = this.chatClient.prompt()
                    .user(finalPrompt)
                    .call()
                    .entity(ResumeAndChannelAnalysisDTO.class);

            // 步骤 4: 使用ObjectMapper手动解析清理后的纯净JSON
        } catch (Exception e) {
            log.error("调用AI生成报告失败，sessionId: 错误: ,{}", e.getMessage());
        }
        log.info("成功从AI获取到会话的结构化报告{}", reportDTO);
        return reportDTO;
    }


    public TurnAnalysisResponse aiInterviewWithDialogue(String analysisPrompt) {
        return this.chatClient
                .prompt()
                .user(analysisPrompt)
                .call()
                .entity(TurnAnalysisResponse.class);
    }

    public String aiInterviewByAnalysis(String aiPrompt, String aiMessage) {
        return this.chatClient
                .prompt(aiPrompt)
                .user(aiMessage)
                .call().content();
    }

    public String aiInterviewByrecommendations(String prompt, String message) {
        return this.chatClient
                .prompt(prompt)
                .user(message)
                .call().content();
    }
    public String aiInterviewGeneratePersonalReport(String prompt) {
        return this.chatClient
                .prompt()
                .user(prompt)
                .call().content();
    }
    /**
     * 一个简单的工具类，用于从可能包含额外文本的字符串中提取出JSON部分。
     */
    class JsonExtractor {
        public static String extractJson(String text) {
            if (text == null || text.trim().isEmpty()) {
                return null;
            }
            int firstBrace = text.indexOf('{');
            int lastBrace = text.lastIndexOf('}');
            if (firstBrace != -1 && lastBrace != -1 && lastBrace > firstBrace) {
                return text.substring(firstBrace, lastBrace + 1);
            }
            return null;
        }
    }

    /**
     * 专为实时视频+图片分析设计的提示词。
     * 增加了更多维度的输入数据和更详细的数据释义，以提升AI分析的准确性。
     */
    private static final String REALTIME_VIDEO_PICTURE_ANALYSIS_PROMPT =
            """
                    你是一位顶级的AI面试行为分析官，极其擅长从细微的非语言信号中解读候选人的心理状态。
                    你的任务是根据以下提供的候选人实时行为数据，用中文生成一份结构化的即时状态反馈。
                    
                    # 核心规则
                    1.  **聚焦核心状态**：你的分析必须严格围绕候选人的 **眼神交流质量** 和 **情绪紧张程度** 展开。
                    2.  **循证分析**：你的每一句结论都必须基于我提供的数据，不允许凭空想象。
                    3.  **专业且简洁**：语言要专业、精炼，符合面试辅导的场景。
                    4.  **JSON输出**：必须严格按照我要求的JSON格式输出，不要包含任何Markdown标记或额外文字。
                    
                    # 数据释义 (这是你分析的依据)
                    - `核心紧张度` (String): 对紧张状态的直接定性，如 "高度紧张", "状态放松"。
                    - `平均注意力分数` (Number): 眼神接触质量的核心指标。分数 > 0.9 表示非常专注；0.7-0.9 表示基本专注；< 0.7 表示注意力有明显分散。
                    - `注意力稳定性` (Number): 眼神飘忽程度。该值(标准差) > 0.3 暗示眼神游离，是焦虑的信号。
                    - `总眨眼次数` (Number): 紧张的生理反应。半分钟内 > 20次 是典型的压力信号。
                    - `头部晃动幅度` (Number): 不安的小动作。该值(偏航角标准差) > 4.0 可能与焦虑有关。
                    - `开场表情` / `当前表情` (String): 面部表情的快照，是判断情绪的直接证据。
                    
                     # 输入数据
                    {ANALYSIS_DATA}
                    
                    # 输出要求 (必须是可直接解析的JSON)
                    输出的JSON格式严格如下：
                    ```json
                    {
                      "summary": "一句话总结候选人当前的状态，用于实时显示给用户。",
                      "suggestion": "如果状态不佳，提供一句具体的、可操作的改进建议。如果状态良好，此字段为空字符串。",
                      "status": "状态标识符，只能是 'POSITIVE' 或 'NEEDS_IMPROVEMENT' 中的一个。",
                      "detailedAnalysis": "字符串，其中包含对眼神和情绪两方面表现的详细文字分析过程和结果。"
                    }
                    ```
                    请严格按照指定的JSON格式输出，以便系统存储分析结果。
                    """;
}
