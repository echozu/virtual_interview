package com.echo.virtual_interview.service.impl;

import com.echo.virtual_interview.adapater.ResumeAndChannelAdapter;
import com.echo.virtual_interview.controller.ai.InterviewExpert;
import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.model.dto.interview.ResumeAndChannelAnalysisDTO;
import com.echo.virtual_interview.model.dto.interview.channel.ChannelDetailDTO;
import com.echo.virtual_interview.model.dto.resum.ResumeDataDto;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.echo.virtual_interview.model.entity.ResumeModule;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 异步处理简历和频道元数据的服务
 * 专门用于处理耗时操作，不阻塞主线程
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncMetadataService {

    // ===================== Redis 配置常量 =====================
    /** Redis 元数据 key 前缀（确保唯一性） */
    private static final String REDIS_METADATA_KEY_PREFIX = "interview:metadata:";
    /** Redis 过期时间（24小时，适配面试会话生命周期） */
    private static final long REDIS_METADATA_EXPIRE_HOURS = 24;
    /** Redis 连接超时重试次数（避免瞬时网络问题） */
    private static final int REDIS_RETRY_COUNT = 2;

    // ===================== 依赖注入 =====================
    private final ResumeServiceImpl resumeService;
    private final ResumeModuleServiceImpl resumeModuleService;
    private final InterviewChannelsServiceImpl channelsService;
    private final InterviewExpert interviewExpert;
    private final InterviewDialogueMapper dialogueMapper;
    private final RedisTemplate<String, String> redisTemplate; // 注入RedisTemplate
    private final ObjectMapper objectMapper; // 单独注入，避免重复创建



    /**
     * 异步处理并存储简历和频道的提纯信息（含Redis+数据库双存储）
     * @param sessionId 面试会话ID
     * @param userId 用户ID
     * @param resumeId 简历ID
     * @param channelId 频道ID
     */
    @Async("metadataExecutor") // 指定专用线程池
    @Transactional(rollbackFor = Exception.class) // 数据库操作事务保障
    public void processAndStoreMetadata(String sessionId, Integer userId, Long resumeId, Long channelId) {
        log.info("异步任务开始 - 处理元数据, sessionId: {}, userId: {}", sessionId, userId);

        try {
            // 步骤1: 获取原始数据（简历+频道）
            ResumeDataDto resume = resumeService.getResumeByUserId(userId);
            if (resume == null) {
                log.error("异步任务终止 - 未找到用户[{}]的简历, sessionId: {}", userId, sessionId);
                return;
            }

            List<ResumeModule> resumeModules = resumeModuleService.getResumeModulesByResumId(resumeId);
            ChannelDetailDTO channel = channelsService.getChannelDetailsNoAdd(channelId);
            if (channel == null) {
                log.error("异步任务终止 - 未找到频道[{}]配置, sessionId: {}", channelId, sessionId);
                return;
            }

            // 步骤2: AI提纯元数据
            String metadataPrompt = buildMetadataPrompt(resume, resumeModules, channel);
            ResumeAndChannelAnalysisDTO purifiedMetadata = interviewExpert.aiInterviewWithResumeAndChannelAnalysis(metadataPrompt);
            if (purifiedMetadata == null) {
                log.error("异步任务终止 - AI返回空提纯结果, sessionId: {}", sessionId);
                return;
            }

            // 步骤3: 转换元数据为带提示的JSON字符串
            String metadataJson = convertMetadataToJson(purifiedMetadata);
            if (metadataJson.contains("系统错误：元数据解析失败")) {
                log.warn("异步任务警告 - 元数据JSON解析异常, sessionId: {}", sessionId);
                // 解析失败仍存储（便于后续排查），但不中断流程
            }

            // 步骤4: 存储到Redis（带重试+过期时间）
            boolean redisStoreSuccess = storeMetadataToRedis(sessionId, metadataJson);

            // 步骤5: 存储到数据库（主存储，确保数据持久化）
            InterviewDialogue metadataDialogue = new InterviewDialogue()
                    .setSessionId(sessionId)
                    .setSequence(0) // 0表示元数据轮次
                    .setAiMessage("SYSTEM_METADATA") // 系统元数据标识
                    .setUserMessage(metadataJson) // 存储JSON数据
                    .setTurnAnalysis(null)
                    .setTimestamp(LocalDateTime.now());

            int insertCount = dialogueMapper.insert(metadataDialogue);
            if (insertCount > 0) {
                log.info("异步任务成功 - 数据库元数据存储完成, sessionId: {}, Redis存储状态: {}",
                        sessionId, redisStoreSuccess ? "成功" : "失败");
            } else {
                log.error("异步任务失败 - 数据库元数据插入失败, sessionId: {}", sessionId);
                // 数据库失败时，删除Redis数据（避免数据不一致）
                if (redisStoreSuccess) {
                    deleteMetadataFromRedis(String.valueOf(channelId));
                    log.info("异步任务补偿 - 数据库失败，已删除Redis元数据, sessionId: {}", sessionId);
                }
            }

        } catch (Exception e) {
            // 捕获所有异常，确保线程池不崩溃
            log.error("异步任务异常终止 - sessionId: {}", sessionId, e);
            // 异常补偿：删除已存储的Redis数据（避免脏数据）
            deleteMetadataFromRedis(sessionId);
        }
    }

    /**
     * 存储元数据到Redis（带重试机制）
     * @param sessionId 会话ID
     * @param metadataJson 元数据JSON字符串
     * @return 是否存储成功
     */
    private boolean storeMetadataToRedis(String sessionId, String metadataJson) {
        String redisKey = REDIS_METADATA_KEY_PREFIX + sessionId;
        int retryCount = 0;

        while (retryCount < REDIS_RETRY_COUNT) {
            try {
                // 存储并设置过期时间（24小时）
                redisTemplate.opsForValue().set(
                        redisKey,
                        metadataJson,
                        REDIS_METADATA_EXPIRE_HOURS,
                        TimeUnit.HOURS
                );
                log.info("Redis存储成功 - sessionId: {}, redisKey: {}, 过期时间: {}小时",
                        sessionId, redisKey, REDIS_METADATA_EXPIRE_HOURS);
                return true;
            } catch (Exception e) {
                retryCount++;
                log.error("Redis存储失败（第{}次重试）- sessionId: {}, redisKey: {}",
                        retryCount, sessionId, redisKey, e);
                // 重试间隔（避免瞬时问题）
                if (retryCount < REDIS_RETRY_COUNT) {
                    try {
                        Thread.sleep(500); // 500ms后重试
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break; // 中断时不再重试
                    }
                }
            }
        }
        return false;
    }

    /**
     * 从Redis删除元数据（补偿操作）
     * @param channelId 会话ID
     */
    private void deleteMetadataFromRedis(String channelId) {
        String redisKey = REDIS_METADATA_KEY_PREFIX + channelId;
        try {
            Boolean deleteSuccess = redisTemplate.delete(redisKey);
            if (Boolean.TRUE.equals(deleteSuccess)) {
                log.info("Redis删除成功 - sessionId: {}, redisKey: {}", channelId, redisKey);
            } else if (Boolean.FALSE.equals(deleteSuccess)) {
                log.info("Redis删除提示 - 键不存在, sessionId: {}, redisKey: {}", channelId, redisKey);
            }
        } catch (Exception e) {
            log.error("Redis删除失败 - sessionId: {}, redisKey: {}", channelId, redisKey, e);
        }
    }

    /**
     * 转换元数据为带提示的JSON字符串
     */
    private String convertMetadataToJson(ResumeAndChannelAnalysisDTO metadata) {
        try {
            String rawJson = objectMapper.writeValueAsString(metadata);
            // 提示信息：明确AI使用规则（与原逻辑一致）
            String promptPrefix = """
                【面试核心参考信息：以下是候选人简历与面试频道的关键信息，所有提问必须基于此】
                1. 你是该面试的AI面试官，必须优先使用这些信息进行提问
                2. 问题需紧扣简历中的具体项目/技能
                3. 频道：即为用户想要面试的公司和职位、用户的类型(实习、社招等)，你必须以此为基础要求去提出相符合的问题
                4. 重点关注matchAnalysis中的建议提问领域和缺失点
                5. 禁止脱离以下信息提出无关问题
                
                核心数据：
                """;
            return promptPrefix + rawJson;
        } catch (JsonProcessingException e) {
            log.error("元数据JSON解析失败", e);
            return "【系统错误：元数据解析失败】";
        }
    }

    /**
     * 构建AI提纯元数据的提示词
     */
    private String buildMetadataPrompt(ResumeDataDto resume, List<ResumeModule> resumeModules, ChannelDetailDTO channel) {
        ResumeAndChannelAdapter adapter = new ResumeAndChannelAdapter();
        String formattedResume = adapter.formatResumeToMarkdown(resume, resumeModules);
        String formattedChannel = adapter.formatChannelToMarkdown(channel);

        return """
            请帮我从以下简历和频道信息中提取与面试相关的核心内容，进行提纯和结构化处理：
            
            1. 简历信息：
            ---
            %s
            ---
            
            2. 频道（面试配置）信息：
            ---
            %s
            ---
            
            处理要求：
            1. 只保留与职位相关的核心信息，去除无关内容
            2. 结构化展示，包括候选人的核心技能、相关工作经历、项目经验，以及面试的目标公司、职位要求等
            3. 突出与职位要求相匹配的点
            4. 输出格式为JSON，包含resumeSummary和channelSummary两个主要部分
            """.formatted(formattedResume, formattedChannel);
    }
}