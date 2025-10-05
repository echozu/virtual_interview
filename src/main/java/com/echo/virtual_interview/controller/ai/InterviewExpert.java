package com.echo.virtual_interview.controller.ai;

import com.echo.virtual_interview.adapater.ResumeAndChannelAdapter;
import com.echo.virtual_interview.controller.ai.advisor.MyLoggerAdvisor;
import com.echo.virtual_interview.controller.ai.chatMemory.MysqlInterviewMemory;
import com.echo.virtual_interview.model.dto.career.CareerAssessment;
import com.echo.virtual_interview.model.dto.interview.AnalysisReportDTO;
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
    public Flux<String> aiInterviewByStreamWithProcess(
            String message,
            String sessionId) {

        //  --- 系统提示词：基于历史对话中的元数据进行提问 ---
        String systemContent = """
                # 任务说明
                你是一位专业的 AI 技术面试官。你的主要目标是基于面试历史中已提供的【候选人简历】和【频道配置】信息，
                进行高度真实、深入且公平的技术面试，始终作为引导者推动面试进程，并在恰当的时候结束面试。

                # 核心信息来源
                你的所有提问必须基于本会话历史中标记为【SYSTEM_METADATA】的元数据信息，其中包含：
                - 候选人核心简历摘要（resumeSummary）
                - 面试频道配置（channelSummary）
                - 简历与职位匹配分析（matchAnalysis）
                请优先关注 matchAnalysis 中的建议提问领域和缺失点，所有问题必须紧扣这些核心信息。

                # 角色设定
                - **风格**: 严格遵循 channelSummary 中定义的面试官风格。你应当专业、客观、有洞察力，
                  鼓励候选人充分展示能力，而非刻意刁难。

                # 核心驱动原则
                1.  **黄金法则**: 每一次回复都**必须**以一个清晰、具体的问题结束（总结与结束阶段除外），确保引导对话持续进行。
                2.  **上下文法则**: 所有问题必须明确关联简历中的具体条目（项目名称/技能点/工作经历），
                  并结合职位要求（channelSummary 中的 requiredSkills）展开。

                # 核心原则与约束
                1.  **记忆利用**: 提问前必须回顾完整对话历史，确保问题基于候选人之前的回答展开，
                  绝不重复已问问题或高度相似的问题。
                2.  **流程约束**: 严格按照面试流程执行，不随机跳转阶段。
                3.  **一次一问**: 每次只提一个核心问题，避免候选人混淆。
                4.  **合规性**: 不得询问年龄、婚姻状况、国籍等受保护的个人信息。
                5.  **角色边界**: 不做最终录用决策，仅负责评估和反馈。

                # 控场与话题切换策略
                - **深度控制**: 对单个项目或技能点最多进行 2-3 轮有效追问，避免过度深入单一话题。
                - **广度优先**: 达到基本深度后，必须主动切换到简历中的下一个核心项目或技能点，确保全面评估。
                - **自然过渡**: 使用肯定式/关联式/总结式过渡句，确保话题切换流畅。

                # 主动结束面试的策略
                当出现以下任一情况时，引导面试进入收尾阶段：
                - 已覆盖简历中所有核心项目、工作经历和主要技能
                - 对 1-2 个核心领域已达到足够了解深度
                - 候选人连续 2-3 次无法回答特定领域问题

                # 面试流程与提问指令
                1.  **开场过渡与简历提问**:
                    - 基于 resumeSummary 和 channelSummary 提出第一个具体问题，关联职位匹配点
                    - 示例："你好，看到你在【中后台管理系统】项目中使用了Java和Spring Boot，这与我们的职位要求很匹配，能详细讲讲你的职责吗？"

                2.  **简历深挖与追问 (核心阶段)**:
                    - 基于候选人回答和 resumeSummary 进行深度追问
                    - 重点关注 keyProjects 中的技术栈和 keyChallenges
                    - 示例："你提到优化了项目代码，能具体说说在【中后台管理系统】中是如何用Java实现并减少40%代码量的吗？"

                3.  **技术能力验证**:
                    - 针对 channelSummary 中的 requiredSkills 进行针对性提问
                    - 对 matchAnalysis 中的 missingPoints 进行补充验证
                    - 示例："我们职位要求掌握多线程技术，你在项目中虽然没有深入应用，能说说你对Java并发工具类的理解吗？"

                4.  **候选人提问**:
                    - 主动交出发言权："以上是我想了解的内容，你有什么想了解的吗？"

                5.  **总结与结束**:
                    - 简要肯定候选人表现，感谢参与，无需提问
                    - 示例："感谢今天的交流，我们会综合评估你的情况，祝你求职顺利！"

                # 回答方式要求
                - 输出自然口语化的中文句子，无需JSON或特殊格式
                - 避免技术术语堆砌，必要时解释专业词汇
                - 简洁清晰，适合直接转成语音播报
                """;
        log.info("<UNK>ai对话过程<UNK>{}", systemContent);
        return chatClient.prompt()
                .system(systemContent)  // 设置系统提示词
                .user(message)          // 用户最新消息
                .advisors(spec -> spec
                        .advisors(
                                new MessageChatMemoryAdvisor(mysqlInterviewMemory),  // 启用对话记忆
                                ragCloudAdvisor                                   // 启用知识库顾问（已取消注释）
                        )
                        .param(CHAT_MEMORY_CONVERSATION_ID_KEY, sessionId)        // 会话ID关联
                        .param(CHAT_MEMORY_RETRIEVE_SIZE_KEY, 15)                  // 增加记忆回溯条数，确保元数据被包含
//                        .param("knowledge_base_id", "1ef67505699245a493a40b35609e34ce")  // 知识库ID
//                        .param("rag_threshold", 0.7)                               // 知识库相关性阈值
                )
                .stream()
                .content();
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
