package com.echo.virtual_interview.service.impl;

import com.echo.virtual_interview.constant.ASRProperties;
import com.echo.virtual_interview.constant.ASTProperties;
import com.echo.virtual_interview.model.dto.interview.ChatMessage;
import com.echo.virtual_interview.model.dto.interview.audio.AudioResponseDto;
import com.echo.virtual_interview.service.IInterviewService;
import com.echo.virtual_interview.utils.ast.XunfeiAstClient;
import com.echo.virtual_interview.utils.rtasr.DraftWithOrigin;
import com.echo.virtual_interview.utils.rtasr.IflytekAsrClient;
import com.echo.virtual_interview.utils.tst.TtsService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.java_websocket.drafts.Draft;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 【完整业务流程说明】
 * 该服务负责处理从用户语音输入到AI语音回复的全链路流程，包含两种核心模式：
 *
 * 一、常规语音识别模式流程（语音→文本→AI文本回复）：
 * 1. 前端通过WebSocket发送音频流片段 → 调用processAudioChunkWithASR()或processAudioChunkWithAST()
 *    - 为会话创建对应客户端（createAndConnectClientWithASR()或createAndConnectClientWithAST()）
 *    - 初始化会话资源（缓冲区、音频队列、定时发送任务）
 *    - 将音频片段存入阻塞队列等待发送
 * 2. 定时任务从队列取音频 → 通过对应客户端发送到讯飞服务器
 * 3. 接收讯飞实时识别结果 → 触发onMessageCallback回调
 *    - 识别文本追加到transcriptBuffers缓冲区
 * 4. 前端发送结束信号 → 调用endAudioStream()
 *    - 向队列添加END_OF_STREAM_MARKER标记
 * 5. 定时任务检测到结束标记 → 调用客户端sendEnd()
 * 6. 连接关闭 → 触发onCloseCallback回调
 *    - 获取完整识别文本（transcriptBuffers）
 *    - 调用interviewService.interviewProcess()获取AI文本回复
 *    - 通过messagingTemplate推送给前端
 *    - 调用cleanupSessionResources()清理会话资源
 *
 * 二、TTS流式响应模式流程（语音→文本→AI流式回复→语音）：
 * 1. 前端通过WebSocket发送音频流片段 → 调用processAudioChunkTTSWithASR()或processAudioChunkTTSWithAST()
 *    - 为会话创建对应TTS模式的客户端
 *    - 初始化会话资源（同常规模式）
 *    - 将音频片段存入阻塞队列等待发送
 * 2. 定时任务发送音频→接收实时识别结果 → 触发onMessageCallback回调
 *    - 文本追加到缓冲区
 *    - 同时通过messagingTemplate实时推送用户转录文本到前端
 * 3. 前端发送结束信号 → 调用endAudioStream()（同常规模式）
 * 4. 连接关闭 → 触发onCloseCallback回调
 *    - 获取完整识别文本
 *    - 调用handleStreamingAiResponse_Reactive()启动响应式处理链
 * 5. 响应式处理链流程：
 *    a. 调用interviewService.interviewProcess()获取AI流式文本
 *    b. 实时推送AI文本到前端（DEST_AI_TRANSCRIPT）
 *    c. 收集完整AI回复并按标点分句
 *    d. 对每个句子调用reactiveSynthesizeSentence()进行TTS合成
 *    e. 将音频片段通过AudioResponseDto推送给前端
 *    f. 所有音频发送完成后推送结束信号
 *    g. 最终调用cleanupSessionResources()清理资源
 *
 * 三、资源管理流程：
 * 1. 会话级资源：通过sessionId关联（客户端、缓冲区、队列、定时任务）
 * 2. 服务关闭：@PreDestroy注解的shutdown()方法
 *    - 关闭所有活跃连接
 *    - 停止调度线程池
 *    - 清理所有会话资源
 */

@Slf4j
@Service
public class AsrProcessingService {

    private static final byte[] END_OF_STREAM_MARKER = new byte[0];
    private static final Path AUDIO_LOG_DIRECTORY = Paths.get("asr_audio_logs");
    // 定义用于切分句子的标点符号集
    private static final String SENTENCE_DELIMITERS = "，。！？,!?";

    private final IInterviewService interviewService;
    private final SimpMessagingTemplate messagingTemplate;
    private final ASRProperties asrProperties;
    private final ASTProperties astProperties;
    private final Map<String, StringBuilder> transcriptBuffers = new ConcurrentHashMap<>();
    private final Map<String, BlockingQueue<byte[]>> audioQueues = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> sendingTasks = new ConcurrentHashMap<>();

    // AST客户端的映射
    private final Map<String, XunfeiAstClient> activeAstClients = new ConcurrentHashMap<>();
    // ASR客户端的映射
    private final Map<String, IflytekAsrClient> activeAsrClients = new ConcurrentHashMap<>();
    
    // 【AST专用】存储每个seg_id对应的最新识别文本（按官方示例）
    private final Map<String, Map<Integer, String>> astSegmentResults = new ConcurrentHashMap<>();
    // 【AST专用】存储最终识别结果（只有当seg的ls=true时才追加到这里）
    private final Map<String, StringBuilder> astFinalResults = new ConcurrentHashMap<>();

    private final ScheduledExecutorService sendingScheduler;
    // 定义用户实时转写文本的目标地址
    private static final String DEST_USER_TRANSCRIPT = "/queue/interview/transcript.user";

    // 定义AI实时回复文本的目标地址
    private static final String DEST_AI_TRANSCRIPT = "/queue/interview/transcript.assistant";
    @Autowired
    private TtsService ttsService; // 注入语音合成服务
    // 用于防止 onCloseCallback 重复执行业务逻辑的标志位
    private final Map<String, AtomicBoolean> hasProcessedFlags = new ConcurrentHashMap<>();
    // 用于防止 cleanupSessionResources 递归或并发执行的锁
    private final Set<String> cleaningUpSessions = ConcurrentHashMap.newKeySet();
    // 用于防止 interviewProcess 并发执行的锁
    private final Set<String> processingSessions = ConcurrentHashMap.newKeySet();
    /**
     * 构造函数
     * 初始化ASR处理服务，设置核心线程池大小，初始化依赖组件
     * @param asrProperties、astProperties 讯飞配置参数
     * @param interviewService 面试业务处理服务
     * @param messagingTemplate 消息发送模板
     */
    public AsrProcessingService(ASRProperties asrProperties,ASTProperties astProperties, IInterviewService interviewService, SimpMessagingTemplate messagingTemplate) {
        this.asrProperties = asrProperties;
        this.astProperties = astProperties;
        this.interviewService = interviewService;
        this.messagingTemplate = messagingTemplate;
        int corePoolSize = Math.max(4, Runtime.getRuntime().availableProcessors());
        this.sendingScheduler = Executors.newScheduledThreadPool(corePoolSize);
        log.info("ASR和AST发送调度器已初始，核心线程数: {}", corePoolSize);
    }

    /**
     * 处理音频片段（常规模式 - ASR）
     * 接收音频数据块，将其放入对应会话的音频队列，用于后续ASR识别
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @param audioData 音频数据字节数组
     */
    public void processAudioChunkWithASR(String sessionId, Integer userId, byte[] audioData) {
        activeAsrClients.computeIfAbsent(sessionId, key -> createAndConnectClientWithASR(key, userId));
        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
        if (queue != null) {
            if (!queue.offer(audioData)) {
                log.warn("会话 {} 的音频缓冲队列已满，可能会丢失数据。", sessionId);
            }
        } else {
            log.error("严重错误: 会话 {} 对应的音频队列未找到！", sessionId);
        }
    }

    /**
     * 处理音频片段（常规模式 - AST）
     * 接收音频数据块，将其放入对应会话的音频队列，用于后续AST识别
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @param audioData 音频数据字节数组
     */
    public void processAudioChunkWithAST(String sessionId, Integer userId, byte[] audioData) {
        activeAstClients.computeIfAbsent(sessionId, key -> createAndConnectClientWithAST(key, userId));
        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
        if (queue != null) {
            if (!queue.offer(audioData)) {
                log.warn("会话 {} 的音频缓冲队列已满，可能会丢失数据。", sessionId);
            }
        } else {
            log.error("严重错误: 会话 {} 对应的音频队列未找到！", sessionId);
        }
    }

    /**
     * 处理音频片段（TTS流式响应模式 - ASR）
     * 接收音频数据块，将其放入对应会话的音频队列，用于ASR识别并后续进行TTS合成
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @param audioData 音频数据字节数组
     */
    public void processAudioChunkTTSWithASR(String sessionId, Integer userId, byte[] audioData) {
        activeAsrClients.computeIfAbsent(sessionId, key -> createAndConnectClientTTSWithASR(key, userId));
        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
        if (queue != null) {
            if (!queue.offer(audioData)) {
                log.warn("会话 {} 的音频缓冲队列已满，可能会丢失数据。", sessionId);
            }
        } else {
            log.error("严重错误: 会话 {} 对应的音频队列未找到！", sessionId);
        }
    }

    /**
     * 处理音频片段（TTS流式响应模式 - AST）
     * 接收音频数据块，将其放入对应会话的音频队列，用于AST识别并后续进行TTS合成
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @param audioData 音频数据字节数组
     */
    public void processAudioChunkTTSWithAST(String sessionId, Integer userId, byte[] audioData) {
        activeAstClients.computeIfAbsent(sessionId, key -> createAndConnectClientTTSWithAST(key, userId));
        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
        if (queue != null) {
            if (!queue.offer(audioData)) {
                log.warn("会话 {} 的音频缓冲队列已满，可能会丢失数据。", sessionId);
            }
        } else {
            log.error("严重错误: 会话 {} 对应的音频队列未找到！", sessionId);
        }
    }

    /**
     * 结束音频流
     * 向指定会话的音频队列中添加流结束标记，触发后续的完整文本处理流程
     * @param sessionId 会话ID，用于标识唯一会话
     */
    public void endAudioStream(String sessionId) {
        log.info("会话 {} 收到结束信号，将结束标记放入队列。", sessionId);
        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
        if (queue != null) {
            queue.offer(END_OF_STREAM_MARKER);
        } else {
            log.warn("会话 {} 的音频队列已不存在，可能已被清理。", sessionId);
        }
    }

    /**
     * 创建并连接ASR客户端（常规模式）
     * 为指定会话创建讯飞ASR客户端，建立WebSocket连接，设置消息回调和关闭回调
     * 启动定时任务发送音频数据，处理识别结果并调用AI服务
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @return 已连接的IflytekAsrClient实例，连接失败则返回null
     */
    /**
     * 创建并连接ASR客户端（常规模式）
     * 1. 初始化幂等性标志位 hasProcessedFlags
     * 2. 在 onCloseCallback 中增加幂等性检查
     * 3. 移除 catch 块中的 cleanupSessionResources 调用，改为向上抛出异常
     */
    private IflytekAsrClient createAndConnectClientWithASR(String sessionId, Integer userId) {
        log.info("为会话 {} 创建新的讯飞ASR客户端及相关资源（常规模式）", sessionId);

        transcriptBuffers.put(sessionId, new StringBuilder());
        audioQueues.put(sessionId, new LinkedBlockingQueue<>());
        // 【新增】初始化处理标志位为 false
        hasProcessedFlags.put(sessionId, new AtomicBoolean(false));

        try {
            String url = IflytekAsrClient.getHandshakeUrl(
                    asrProperties.getHost(),
                    asrProperties.getAppid(),
                    asrProperties.getSecretKey()
            );
            Draft draft = new DraftWithOrigin(asrProperties.getHost());

            Consumer<String> onMessageCallback = (transcribedText) -> {
                StringBuilder buffer = transcriptBuffers.get(sessionId);
                if (StringUtils.hasText(transcribedText) && buffer != null) {
                    log.info("[实时转写-ASR] 会话: {} 追加文本: '{}'", sessionId, transcribedText);
                    buffer.append(transcribedText);
                }
            };

            Runnable onCloseCallback = () -> {
                // 【新增】幂等性检查，确保业务逻辑只被执行一次
                AtomicBoolean hasProcessed = hasProcessedFlags.get(sessionId);
                if (hasProcessed == null || !hasProcessed.compareAndSet(false, true)) {
                    log.warn("会话 {} 的业务逻辑已被触发或正在触发，忽略本次常规模式的回调。", sessionId);
                    cleanupSessionResources(sessionId); // 仍然尝试清理，以防是重复的客户端实例
                    return;
                }

                log.info("ASR连接关闭，开始处理会话 {} 的完整转写结果并清理资源。", sessionId);
                StringBuilder finalTranscriptBuilder = transcriptBuffers.get(sessionId);
                String fullText = (finalTranscriptBuilder != null) ? finalTranscriptBuilder.toString().trim() : "";
                if (StringUtils.hasText(fullText)) {
                    log.info("[业务流-ASR] 会话: {}, 用户: {}. 完整识别文本: '{}'，即将发送给AI处理。", sessionId, userId, fullText);
                    interviewService.interviewProcess(fullText, sessionId, userId)
                            .subscribe(aiReply -> {
                                log.info("发送AI回复给用户 {}: {}", userId, aiReply);
                                messagingTemplate.convertAndSendToUser(
                                        userId.toString(),
                                        "/queue/interview/answer",
                                        new ChatMessage("assistant", aiReply)
                                );
                            });
                } else {
                    log.warn("[业务流-ASR] 会话: {} 的最终转写文本为空，不调用AI服务。", sessionId);
                }
                cleanupSessionResources(sessionId);
            };

            IflytekAsrClient client = new IflytekAsrClient(new URI(url), draft, onMessageCallback, onCloseCallback);
            client.setConnectionLostTimeout(60);
            client.connectBlocking(5, TimeUnit.SECONDS);

            if (client.isOpen()) {
                log.info("讯飞ASR客户端连接成功，启动定时发送任务。SessionID: {}", sessionId);
                ScheduledFuture<?> task = sendingScheduler.scheduleAtFixedRate(() -> {
                    try {
                        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
                        IflytekAsrClient currentClient = activeAsrClients.get(sessionId);
                        if (currentClient == null || !currentClient.isOpen() || queue == null) {
                            return;
                        }
                        byte[] chunk = queue.take();
                        if (chunk == END_OF_STREAM_MARKER) {
                            log.info("检测到会话 {} 的结束标记，正在发送最后的数据帧并停止任务。", sessionId);
                            currentClient.sendEnd();
                            ScheduledFuture<?> self = sendingTasks.get(sessionId);
                            if (self != null) {
                                self.cancel(false);
                            }
                        } else {
                            currentClient.sendAudio(chunk);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        log.warn("会话 {} 的音频发送任务被中断。", sessionId);
                    } catch (Exception e) {
                        log.error("会话 {} 的音频发送任务出现未知异常，将停止该任务。", sessionId, e);
                        ScheduledFuture<?> self = sendingTasks.get(sessionId);
                        if (self != null) {
                            self.cancel(true);
                        }
                    }
                }, 40, 40, TimeUnit.MILLISECONDS);
                sendingTasks.put(sessionId, task);
                return client;
            } else {
                // 【修改点】不在这里清理，而是抛出异常
                throw new IllegalStateException("讯飞ASR客户端连接失败. SessionID: " + sessionId);
            }
        } catch (Exception e) {
            // 【修改点】将任何异常包装后向上抛出
            throw new RuntimeException("创建讯飞ASR客户端时发生严重异常. SessionID: " + sessionId, e);
        }
    }
    /**
     * 创建并连接AST客户端（常规模式）
     * 为指定会话创建讯飞AST客户端，建立连接，设置消息回调和关闭回调
     * 启动定时任务发送音频数据，处理识别结果并调用AI服务
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @return 已连接的XunfeiAstClient实例，连接失败则返回null
     */
    private XunfeiAstClient createAndConnectClientWithAST(String sessionId, Integer userId) {
        log.info("为会话 {} 创建新的讯飞AST客户端及相关资源（常规模式）", sessionId);

        transcriptBuffers.put(sessionId, new StringBuilder());
        audioQueues.put(sessionId, new LinkedBlockingQueue<>());
        // 【新增】初始化处理标志位为 false
        hasProcessedFlags.put(sessionId, new AtomicBoolean(false));
        
        // 【AST专用】初始化seg_id结果映射和最终结果
        astSegmentResults.put(sessionId, new ConcurrentHashMap<>());
        astFinalResults.put(sessionId, new StringBuilder());

        try {
            XunfeiAstClient.AsrResultCallback onMessageCallback = (segId, text, isLast) -> {
                Map<Integer, String> segmentMap = astSegmentResults.get(sessionId);
                StringBuilder finalResult = astFinalResults.get(sessionId);
                
                if (segmentMap != null && finalResult != null && StringUtils.hasText(text)) {
                    String existingText = segmentMap.get(segId);
                    
                    if (existingText == null) {
                        // 首次收到该seg_id的文本
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST] 会话: {} | seg_id={} | 首次 | 文本='{}'", 
                                sessionId, segId, text);
                    } else if (text.contains(existingText)) {
                        // 新文本包含旧文本 → 累积更新，替换
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST] 会话: {} | seg_id={} | 累积更新 | 旧='{}'字 | 新='{}'字", 
                                sessionId, segId, existingText.length(), text.length());
                    } else if (existingText.contains(text)) {
                        // 旧文本包含新文本 → 可能是标点修正，忽略
                        log.debug("[实时转写-AST] 会话: {} | seg_id={} | 标点修正 | 忽略文本='{}'", 
                                sessionId, segId, text);
                    } else {
                        // 新旧文本无包含关系 → 新内容，追加到finalResult
                        finalResult.append(existingText);
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST] 会话: {} | seg_id={} | 新内容追加 | 追加='{}'，新段='{}'", 
                                sessionId, segId, existingText, text);
                    }
                    
                    // 如果该段识别结束，添加到最终结果
                    if (isLast) {
                        String finalSegText = segmentMap.get(segId);
                        if (!finalResult.toString().contains(finalSegText)) {
                            finalResult.append(finalSegText);
                        }
                        log.info("[实时转写-AST] 会话: {} | seg_id={} 已结束，最终结果: '{}'", 
                                sessionId, segId, finalResult.toString());
                    }
                }
            };

            Runnable onCloseCallback = () -> {
                // 【新增】幂等性检查
                AtomicBoolean hasProcessed = hasProcessedFlags.get(sessionId);
                if (hasProcessed == null || !hasProcessed.compareAndSet(false, true)) {
                    log.warn("会话 {} 的业务逻辑已被触发或正在触发，忽略本次常规模式的回调。", sessionId);
                    cleanupSessionResources(sessionId);
                    return;
                }

                log.info("AST连接关闭，开始处理会话 {} 的完整转写结果并清理资源。", sessionId);
                StringBuilder finalTranscriptBuilder = astFinalResults.get(sessionId);
                Map<Integer, String> segmentMap = astSegmentResults.get(sessionId);
                String fullText = (finalTranscriptBuilder != null) ? finalTranscriptBuilder.toString().trim() : "";
                
                // 【修复】追加最后一段未完成的文本（如果存在且未包含在finalResult中）
                if (segmentMap != null && !segmentMap.isEmpty()) {
                    String lastSegment = segmentMap.get(0); // 通常seg_id为0
                    if (lastSegment != null && !fullText.contains(lastSegment)) {
                        fullText = fullText + lastSegment;
                        log.info("[业务流-AST] 追加最后一段文本: '{}'", lastSegment);
                    }
                }
                
                fullText = fullText.trim();
                
                if (StringUtils.hasText(fullText)) {
                    log.info("[业务流-AST] 会话: {}, 用户: {}. 完整识别文本: '{}'，即将发送给AI处理。", sessionId, userId, fullText);
                    interviewService.interviewProcess(fullText, sessionId, userId)
                            .subscribe(aiReply -> {
                                log.info("发送AI回复给用户 {}: {}", userId, aiReply);
                                messagingTemplate.convertAndSendToUser(
                                        userId.toString(),
                                        "/queue/interview/answer",
                                        new ChatMessage("assistant", aiReply)
                                );
                            });
                } else {
                    log.warn("[业务流-AST] 会话: {} 的最终转写文本为空，不调用AI服务。", sessionId);
                }
                cleanupSessionResources(sessionId);
            };

            XunfeiAstClient client = new XunfeiAstClient(
                    astProperties.getAppid(),
                    astProperties.getAccessKeyId(),
                    astProperties.getSecretKey(),
                    onMessageCallback,
                    onCloseCallback
            );

            boolean connected = client.connect();
            if (connected) {
                log.info("讯飞AST客户端连接成功，启动定时发送任务。SessionID: {}", sessionId);
                ScheduledFuture<?> task = sendingScheduler.scheduleAtFixedRate(() -> {
                    try {
                        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
                        XunfeiAstClient currentClient = activeAstClients.get(sessionId);
                        if (currentClient == null || !currentClient.isOpen() || queue == null) {
                            return;
                        }
                        byte[] chunk = queue.take();
                        if (chunk == END_OF_STREAM_MARKER) {
                            log.info("检测到会话 {} 的结束标记，正在发送最后的数据帧并停止任务。", sessionId);
                            currentClient.sendEnd();
                            ScheduledFuture<?> self = sendingTasks.get(sessionId);
                            if (self != null) {
                                self.cancel(false);
                            }
                        } else {
                            currentClient.sendAudio(chunk);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        log.warn("会话 {} 的音频发送被中断。", sessionId);
                    } catch (Exception e) {
                        log.error("会话 {} 的音频发送任务出现未知异常，将停止该任务。", sessionId, e);
                        ScheduledFuture<?> self = sendingTasks.get(sessionId);
                        if (self != null) {
                            self.cancel(true);
                        }
                    }
                }, 40, 40, TimeUnit.MILLISECONDS);
                sendingTasks.put(sessionId, task);
                return client;
            } else {
                // 【修改点】抛出异常
                throw new IllegalStateException("讯飞AST客户端连接失败. SessionID: " + sessionId);
            }
        } catch (Exception e) {
            // 【修改点】抛出异常
            throw new RuntimeException("创建讯飞AST客户端时发生严重异常. SessionID: " + sessionId, e);
        }
    }
    /**
     * 创建并连接ASR客户端（TTS流式响应模式）
     * 为指定会话创建讯飞ASR客户端，建立WebSocket连接，设置消息回调和关闭回调
     * 实时推送用户转录文本到前端，音频流结束后触发AI处理和TTS合成流程
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @return 已连接的IflytekAsrClient实例，连接失败则返回null
     */
    private IflytekAsrClient createAndConnectClientTTSWithASR(String sessionId, Integer userId) {
        log.info("为会话 {} 创建新的讯飞ASR客户端及相关资源 (TTS流式响应模式)", sessionId);

        transcriptBuffers.put(sessionId, new StringBuilder());
        audioQueues.put(sessionId, new LinkedBlockingQueue<>());

        try {
            String url = IflytekAsrClient.getHandshakeUrl(
                    asrProperties.getHost(),
                    asrProperties.getAppid(),
                    asrProperties.getSecretKey()
            );
            Draft draft = new DraftWithOrigin(asrProperties.getHost());

            // ASR实时转写回调：将识别的文字片段追加到缓冲区
            Consumer<String> onMessageCallback = (transcribedText) -> {
                // 将结果追加到内部缓冲区，用于最后生成完整文本
                StringBuilder buffer = transcriptBuffers.get(sessionId);
                if (StringUtils.hasText(transcribedText) && buffer != null) {
                    log.info("[实时转写-ASR-TTS] 会话: {} 追加文本: '{}'", sessionId, transcribedText);
                    buffer.append(transcribedText);
                }

                // 将这个实时的、不完整的用户转写文本块，发送给前端
                if (StringUtils.hasText(transcribedText)) {
                    messagingTemplate.convertAndSendToUser(
                            userId.toString(),
                            DEST_USER_TRANSCRIPT,
                            new ChatMessage("user", transcribedText)
                    );
                }
            };

            // ASR结束回调：当用户一句话说完，ASR连接关闭时触发
            Runnable onCloseCallback = () -> {
                log.info("ASR连接关闭，开始处理会话 {} 的完整转写结果。", sessionId);
                StringBuilder finalTranscriptBuilder = transcriptBuffers.get(sessionId);
                String fullText = (finalTranscriptBuilder != null) ? finalTranscriptBuilder.toString().trim() : "";

                if (StringUtils.hasText(fullText)) {
                    // 调用重构后的、完全响应式的处理方法
                    handleStreamingAiResponse_Reactive(fullText, sessionId, userId);
                } else {
                    log.warn("[业务流-ASR-TTS] 会话: {} 的最终转写文本为空，不调用AI服务。", sessionId);
                    // 即使不调用AI，也要清理ASR相关的资源
                    cleanupSessionResources(sessionId);
                }
            };

            IflytekAsrClient client = new IflytekAsrClient(new URI(url), draft, onMessageCallback, onCloseCallback);
            client.setConnectionLostTimeout(60);
            client.connectBlocking(5, TimeUnit.SECONDS);

            if (client.isOpen()) {
                log.info("讯飞ASR客户端(TTS模式)连接成功，启动定时发送任务。SessionID: {}", sessionId);
                ScheduledFuture<?> task = sendingScheduler.scheduleAtFixedRate(() -> {
                    try {
                        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
                        IflytekAsrClient currentClient = activeAsrClients.get(sessionId);

                        if (currentClient == null || !currentClient.isOpen() || queue == null) {
                            return;
                        }

                        byte[] chunk = queue.take();

                        if (chunk == END_OF_STREAM_MARKER) {
                            log.info("检测到会话 {} 的结束标记，正在发送最后的数据帧并停止任务。", sessionId);
                            currentClient.sendEnd();
                            ScheduledFuture<?> self = sendingTasks.get(sessionId);
                            if (self != null) {
                                self.cancel(false);
                            }
                        } else {
                            currentClient.sendAudio(chunk);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        log.warn("会话 {} 的音频发送被中断。", sessionId);
                    } catch (Exception e) {
                        log.error("会话 {} 的音频发送任务出现未知异常，将停止该任务。", sessionId, e);
                        ScheduledFuture<?> self = sendingTasks.get(sessionId);
                        if (self != null) {
                            self.cancel(true);
                        }
                    }
                }, 40, 40, TimeUnit.MILLISECONDS);

                sendingTasks.put(sessionId, task);
                return client;
            } else {
                log.error("讯飞ASR客户端(TTS模式)连接失败. SessionID: {}", sessionId);
                cleanupSessionResources(sessionId);
                return null;
            }

        } catch (Exception e) {
            log.error("创建讯飞ASR客户端(TTS模式)时发生严重异常. SessionID: {}", sessionId, e);
            cleanupSessionResources(sessionId);
            return null;
        }
    }

    /**
     * 创建并连接AST客户端（TTS流式响应模式）
     * 为指定会话创建讯飞AST客户端，建立连接，设置消息回调和关闭回调
     * 实时推送用户转录文本到前端，音频流结束后触发AI处理和TTS合成流程
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     * @return 已连接的XunfeiAstClient实例，连接失败则返回null
     */
    private XunfeiAstClient createAndConnectClientTTSWithAST(String sessionId, Integer userId) {
        log.info("为会话 {} 创建新的讯飞AST客户端及相关资源 (TTS流式响应模式)", sessionId);

        transcriptBuffers.put(sessionId, new StringBuilder());
        audioQueues.put(sessionId, new LinkedBlockingQueue<>());
        
        // 【AST专用】初始化seg_id结果映射和最终结果
        astSegmentResults.put(sessionId, new ConcurrentHashMap<>());
        astFinalResults.put(sessionId, new StringBuilder());

        try {
            // 创建消息回调：处理实时识别结果
            XunfeiAstClient.AsrResultCallback onMessageCallback = (segId, text, isLast) -> {
                Map<Integer, String> segmentMap = astSegmentResults.get(sessionId);
                StringBuilder finalResult = astFinalResults.get(sessionId);
                
                if (segmentMap != null && finalResult != null && StringUtils.hasText(text)) {
                    String existingText = segmentMap.get(segId);
                    
                    if (existingText == null) {
                        // 首次收到该seg_id的文本
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST-TTS] 会话: {} | seg_id={} | 首次 | 文本='{}'", 
                                sessionId, segId, text);
                    } else if (text.contains(existingText)) {
                        // 新文本包含旧文本 → 累积更新，替换
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST-TTS] 会话: {} | seg_id={} | 累积更新 | 旧={}字 | 新={}字", 
                                sessionId, segId, existingText.length(), text.length());
                    } else if (existingText.contains(text)) {
                        // 旧文本包含新文本 → 可能是标点修正，忽略
                        log.debug("[实时转写-AST-TTS] 会话: {} | seg_id={} | 标点修正 | 忽略", 
                                sessionId, segId);
                    } else {
                        // 新旧文本无包含关系 → 新内容，追加到finalResult
                        finalResult.append(existingText);
                        segmentMap.put(segId, text);
                        log.info("[实时转写-AST-TTS] 会话: {} | seg_id={} | 新内容追加 | 追加='{}'，新段='{}'", 
                                sessionId, segId, existingText, text);
                        
                        // 实时发送已完成的段到前端
                        messagingTemplate.convertAndSendToUser(
                                userId.toString(),
                                DEST_USER_TRANSCRIPT,
                                new ChatMessage("user", existingText)
                        );
                    }
                    
                    // 如果该段识别结束，添加到最终结果
                    if (isLast) {
                        String finalSegText = segmentMap.get(segId);
                        if (!finalResult.toString().contains(finalSegText)) {
                            finalResult.append(finalSegText);
                        }
                        log.info("[实时转写-AST-TTS] 会话: {} | seg_id={} 已结束，最终结果: '{}'", 
                                sessionId, segId, finalResult.toString());
                        
                        // 将最后一段完整文本发送给前端
                        messagingTemplate.convertAndSendToUser(
                                userId.toString(),
                                DEST_USER_TRANSCRIPT,
                                new ChatMessage("user", finalSegText)
                        );
                    }
                }
            };

            // 创建关闭回调
            Runnable onCloseCallback = () -> {
                log.info("AST连接关闭，开始处理会话 {} 的完整转写结果。", sessionId);
                StringBuilder finalTranscriptBuilder = astFinalResults.get(sessionId);
                Map<Integer, String> segmentMap = astSegmentResults.get(sessionId);
                String fullText = (finalTranscriptBuilder != null) ? finalTranscriptBuilder.toString().trim() : "";

                // 【修复】追加最后一段未完成的文本（如果存在且未包含在finalResult中）
                if (segmentMap != null && !segmentMap.isEmpty()) {
                    String lastSegment = segmentMap.get(0); // 通常seg_id为0
                    if (lastSegment != null && !fullText.contains(lastSegment)) {
                        fullText = fullText + lastSegment;
                        log.info("[业务流-AST-TTS] 追加最后一段文本: '{}'", lastSegment);
                    }
                }
                
                fullText = fullText.trim();

                if (StringUtils.hasText(fullText)) {
                    // 调用响应式处理方法
                    handleStreamingAiResponse_Reactive(fullText, sessionId, userId);
                } else {
                    log.warn("[业务流-AST-TTS] 会话: {} 的最终转写文本为空，不调用AI服务。", sessionId);
                    cleanupSessionResources(sessionId);
                }
            };

            // 创建新的转写客户端
            XunfeiAstClient client = new XunfeiAstClient(
                    astProperties.getAppid(),
                    astProperties.getAccessKeyId(),
                    astProperties.getSecretKey(),
                    onMessageCallback,
                    onCloseCallback
            );

            // 连接服务
            boolean connected = client.connect();
            if (connected) {
                log.info("讯飞AST客户端(TTS模式)连接成功，启动定时发送任务。SessionID: {}", sessionId);

                // 启动音频发送任务
                ScheduledFuture<?> task = sendingScheduler.scheduleAtFixedRate(() -> {
                    try {
                        BlockingQueue<byte[]> queue = audioQueues.get(sessionId);
                        XunfeiAstClient currentClient = activeAstClients.get(sessionId);

                        if (currentClient == null || !currentClient.isOpen() || queue == null) {
                            return;
                        }

                        byte[] chunk = queue.take();

                        if (chunk == END_OF_STREAM_MARKER) {
                            log.info("检测到会话 {} 的结束标记，正在发送最后的数据帧并停止任务。", sessionId);
                            currentClient.sendEnd();
                            ScheduledFuture<?> self = sendingTasks.get(sessionId);
                            if (self != null) {
                                self.cancel(false);
                            }
                        } else {
                            currentClient.sendAudio(chunk);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        log.warn("会话 {} 的音频发送被中断。", sessionId);
                    } catch (Exception e) {
                        log.error("会话 {} 的音频发送任务出现未知异常，将停止该任务。", sessionId, e);
                        ScheduledFuture<?> self = sendingTasks.get(sessionId);
                        if (self != null) {
                            self.cancel(true);
                        }
                    }
                }, 40, 40, TimeUnit.MILLISECONDS);

                sendingTasks.put(sessionId, task);
                return client;
            } else {
                log.error("讯飞AST客户端(TTS模式)连接失败. SessionID: {}", sessionId);
                cleanupSessionResources(sessionId);
                return null;
            }

        } catch (Exception e) {
            log.error("创建讯飞AST客户端(TTS模式)时发生严重异常. SessionID: {}", sessionId, e);
            cleanupSessionResources(sessionId);
            return null;
        }
    }

    /**
     * 清理会话资源
     * 移除并停止指定会话的定时任务，关闭ASR/AST客户端连接，清空音频队列和转录缓冲区
     * 释放会话相关的所有资源
     * @param sessionId 会话ID，用于标识唯一会话
     */

    private void cleanupSessionResources(String sessionId) {
        // 防止递归调用
        if (!cleaningUpSessions.add(sessionId)) {
            return; // 已经在清理过程中
        }

        try {
            log.info("正在清理会话 {} 的所有资源...", sessionId);

            ScheduledFuture<?> task = sendingTasks.remove(sessionId);
            if (task != null) {
                task.cancel(true);
            }

            // 清理ASR客户端
            IflytekAsrClient asrClient = activeAsrClients.remove(sessionId);
            if (asrClient != null && asrClient.isOpen()) {
                asrClient.close();
            }

            // 清理AST客户端
            XunfeiAstClient astClient = activeAstClients.remove(sessionId);
            if (astClient != null && astClient.isOpen()) {
                astClient.close();
            }

            BlockingQueue<byte[]> queue = audioQueues.remove(sessionId);
            if (queue != null) {
                queue.clear();
            }

            transcriptBuffers.remove(sessionId);
            
            // 【AST专用】清理seg_id结果和最终结果
            astSegmentResults.remove(sessionId);
            astFinalResults.remove(sessionId);
            
            // 清理处理标志位
            hasProcessedFlags.remove(sessionId);

            log.info("会话 {} 的资源清理完毕。", sessionId);
        } finally {
            cleaningUpSessions.remove(sessionId);
        }
    }

    /**
     * 服务关闭方法
     * 应用关闭时调用，关闭所有活跃的ASR和AST客户端连接，停止调度器，清理所有会话资源
     * 确保资源正确释放，避免内存泄漏
     */
    @PreDestroy
    public void shutdown() {
        log.info("正在关闭AsrProcessingService，清理所有活动连接和任务...");
        // 关闭所有ASR客户端
        activeAsrClients.values().forEach(IflytekAsrClient::close);
        // 关闭所有AST客户端
        activeAstClients.values().forEach(XunfeiAstClient::close);

        sendingScheduler.shutdownNow();
        try {
            if (!sendingScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                log.error("ASR发送调度器未能按时关闭。");
            }
        } catch (InterruptedException e) {
            sendingScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // 清理所有资源映射
        activeAsrClients.clear();
        activeAstClients.clear();
        transcriptBuffers.clear();
        audioQueues.clear();
        sendingTasks.clear();

        log.info("AsrProcessingService已成功关闭。");
    }

    /**
     * 处理流式AI响应（响应式）
     * 接收用户完整语音识别文本，调用AI服务获取流式响应，实时推送AI文本到前端
     * 将AI响应文本分句后进行TTS合成，流式推送音频数据到前端，完成后清理资源
     * @param fullText 用户完整语音识别文本
     * @param sessionId 会话ID，用于标识唯一会话
     * @param userId 用户ID，标识当前用户
     */
    private void handleStreamingAiResponse_Reactive(String fullText, String sessionId, Integer userId) {
        log.info("[业务流] 会话: {}, 用户: {}. 完整识别文本: '{}' -> 即将流式请求AI并转为语音", sessionId, userId, fullText);

        // 防止并发处理同一个会话
        if (!processingSessions.add(sessionId)) {
            log.warn("会话 {} 的处理已在进行中，忽略本次请求。", sessionId);
            return;
        }

        try {
            interviewService.interviewProcess(fullText, sessionId, userId)
                    // 1. 将AI的流式文本块实时推给前端（用于界面展示）
                    .doOnNext(aiChunk -> {
                        if (StringUtils.hasText(aiChunk)) {
                            messagingTemplate.convertAndSendToUser(userId.toString(), DEST_AI_TRANSCRIPT, new ChatMessage("assistant", aiChunk));
                        }
                    })
                    // 2. 将所有文本块收集成一个完整的字符串
                    .collectList()
                    .map(chunks -> String.join("", chunks).trim())
                    // 3. 使用 flatMap 将一个Mono<String>转换成一个Flux<AudioResponseDto>
                    .flatMapMany(fullAiResponse -> {
                        if (fullAiResponse.isEmpty()) {
                            log.warn("AI最终响应为空，不进行TTS合成。SessionID: {}", sessionId);
                            return Flux.empty(); // 如果AI没回复，返回一个空流
                        }

                        log.info("AI完整回复: '{}', 准备进行分句TTS。", fullAiResponse);

                        // 4. 将完整回复按标点切分成句子
                        String[] sentences = fullAiResponse.split("(?<=[" + SENTENCE_DELIMITERS + "])");

                        // 5. 使用 Flux.fromArray 和 concatMap 实现TTS的顺序播放
                        // concatMap会保证前一个句子的TTS音频流完全结束后，才开始下一个句子的TTS，确保语音不会重叠。
                        return Flux.fromArray(sentences)
                                .map(String::trim)
                                .filter(StringUtils::hasText)
                                .concatMap(this::reactiveSynthesizeSentence); // 将每个句子响应式地合成为音频流
                    })
                    // 6. 在所有音频流结束后，追加一个最终的结束信号
                    .concatWith(Mono.fromCallable(() -> {
                        log.info("所有TTS任务完成，向用户 {} 发送结束信号。", userId);
                        return new AudioResponseDto(null, true);
                    }))
                    // 7. 将最终的音频DTO（无论是数据还是结束信号）发送给前端
                    .doOnNext(audioDto -> messagingTemplate.convertAndSendToUser(userId.toString(), "/queue/interview/audio.reply", audioDto))
                    // 8. 错误处理
                    .doOnError(error -> log.error("处理AI->TTS流时发生严重错误。SessionID: {}", sessionId, error))
                    // 9. 资源清理。在整个流（包括所有TTS）成功或失败结束后才执行。
                    .doFinally(signalType -> cleanupSessionResources(sessionId))
                    // 10. 订阅并触发整个流程的执行。
                    .subscribe();
        } finally {
            processingSessions.remove(sessionId);
        }
    }

    /**
     * 响应式合成句子（TTS）
     * 将基于回调的TTS服务封装为响应式Flux，实现句子到音频流的转换
     * 接收TTS回调的音频数据，通过Flux推送，完成或出错时通知流状态
     * @param sentence 待合成的句子文本
     * @return 包含音频数据块的Flux<AudioResponseDto>
     */
    private Flux<AudioResponseDto> reactiveSynthesizeSentence(String sentence) {
        return Flux.create(sink -> {
            log.info("开始响应式TTS合成: '{}'", sentence);

            // 定义回调
            Consumer<String> onAudioReceived = audioBase64 -> {
                // 每收到一个音频块，就通过sink推送到流中
                sink.next(new AudioResponseDto(audioBase64, false));
            };

            Runnable onComplete = () -> {
                log.info("句子 '{}' 合成完毕。", sentence);
                // TTS合成结束，通知流完成
                sink.complete();
            };

            Consumer<String> onError = errorMsg -> {
                log.error("句子 '{}' 合成失败: {}", sentence, errorMsg);
                // TTS出错，通知流错误
                sink.error(new RuntimeException("TTS synthesis failed: " + errorMsg));
            };

            // 调用基于回调的TTS服务
            try {
                ttsService.synthesize(sentence, onAudioReceived, onComplete, onError);
            } catch (Exception e) {
                // 捕获立即发生的异常
                sink.error(e);
            }
        });
    }
}
