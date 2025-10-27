package com.echo.virtual_interview.service.impl;

import com.echo.virtual_interview.constant.InterviewPhase;
import com.echo.virtual_interview.constant.TurnCompletionState;
import com.echo.virtual_interview.controller.ai.InterviewAnalysisExpert;
import com.echo.virtual_interview.mapper.InterviewDialogueMapper;
import com.echo.virtual_interview.mapper.InterviewSessionsMapper;
import com.echo.virtual_interview.model.dto.interview.InterviewContext;
import com.echo.virtual_interview.model.entity.InterviewDialogue;
import com.echo.virtual_interview.model.entity.InterviewSessions;
import com.echo.virtual_interview.service.IInterviewSessionsService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.CompletableFuture;
@Service
@Slf4j
public class InterviewPhaseDecisionAndAnalyzerServiceImpl {
    @Resource
    private  InterviewDialogueMapper dialogueMapper;

    @Resource
    private InterviewSessionsMapper sessionsMapper;

    @Resource
    private IInterviewSessionsService sessionsService;


    @Resource
    private InterviewAnalysisExpert interviewAnalysisExpert;
    /**
     * 【异步任务】执行对单轮对话的【内容分析】，并将结果更新回数据库。
     */
    public void performTurnAnalysisAsync(final InterviewDialogue completedDialogue) {
        CompletableFuture.runAsync(() -> {
            try {
                log.info("启动对会话 {} 第 {} 轮的【内容分析】...", completedDialogue.getSessionId(), completedDialogue.getSequence());
                interviewAnalysisExpert.performTurnAnalysisAsync(completedDialogue);
            } catch (Exception e) {
                log.error("在对会话 {} 第 {} 轮进行异步内容分析时发生错误", completedDialogue.getSessionId(), completedDialogue.getSequence(), e);
            }
        });
    }

    /**
     * 【异步任务】执行对单轮对话的【状态决策分析】，获取当前对话的所有对话，以便更新状态，并更新会话的阶段。
     */
    public void performStateAnalysisAsync(final InterviewDialogue completedDialogue) {
        CompletableFuture.runAsync(() -> {
            try {
                log.info("启动对会话 {} 的异步【状态决策分析】...", completedDialogue.getSessionId());

                InterviewSessions session = sessionsMapper.selectById(completedDialogue.getSessionId());
                InterviewPhase currentPhase = InterviewPhase.valueOf(session.getPhase());
                int turnsInCurrentPhase = dialogueMapper.countTurnsInPhase(completedDialogue.getSessionId(), currentPhase.name());

                // 构建一个临时的Context用于决策
                InterviewContext context = new InterviewContext(
                        completedDialogue.getUserMessage(),
                        completedDialogue.getSessionId(),
                        Math.toIntExact(session.getUserId()), // 从session获取
                        currentPhase,
                        "", // metadata不需要，因为分析的是对话本身
                        turnsInCurrentPhase
                );

                // 从数据库获取最新的对话记录用于意图分析
                // 注意：由于phase字段可能存在更新延迟，查询结果可能包含多个阶段的对话
                // 在AI分析时，会为每条对话标注其phase，让AI识别并只关注当前阶段的对话
                List<InterviewDialogue> dialoguesInPhase = dialogueMapper.selectDialoguesByPhase(
                        context.getSessionId(),
                        context.getCurrentPhase().name()
                );
                
                // 反转列表，使其按时间正序排列（旧到新），便于AI按时间顺序理解对话
                if (dialoguesInPhase != null && !dialoguesInPhase.isEmpty()) {
                    java.util.Collections.reverse(dialoguesInPhase);
                } else {
                    log.warn("会话 {} 查询不到任何已完成的对话，跳过意图分析", context.getSessionId());
                    return; // 没有对话可分析，直接返回
                }

                // 调用意图分析助手
                TurnCompletionState decision = interviewAnalysisExpert.analyzeTurnCompletionState(
                        context.getCurrentPhase(),
                        dialoguesInPhase
                );
                log.info("状态分析AI决策结果: {}", decision);

                // 结合AI决策和固定规则进行最终判断
                if (shouldTransition(decision, context)) {
                    InterviewPhase nextPhase = context.getCurrentPhase().next();
                    sessionsService.updatePhase(context.getSessionId(), nextPhase);
                    log.info("【状态转换】会话 {} 状态已从 {} 更新为 {}", context.getSessionId(), context.getCurrentPhase(), nextPhase);
                }

            } catch (Exception e) {
                log.error("在对会话 {} 进行异步状态分析时发生错误，将退回到轮次计数兜底策略: {}", completedDialogue.getSessionId(), e.getMessage());
                // 【兜底策略】如果AI分析失败，则使用轮次计数法
                InterviewContext context = buildContextForFallback(completedDialogue.getSessionId()); // 需要一个构建上下文的辅助方法
                if (isTransitionRequiredByTurnCount(context)) {
                    InterviewPhase nextPhase = context.getCurrentPhase().next();
                    sessionsService.updatePhase(context.getSessionId(), nextPhase);
                    log.info("【兜底转换】会话 {} 状态已从 {} 更新为 {}", context.getSessionId(), context.getCurrentPhase(), nextPhase);
                }
            }
        });
    }


    /**
     * 为兜底策略（Fallback）构建一个最小化的上下文环境。
     * 当主决策AI（意-图分析）失败时，此方法被调用，
     * 以便备用的轮次计数法能够获取必要的信息来决定是否转换阶段。
     *
     * @param sessionId 当前会话ID
     * @return 一个包含执行兜底决策所需信息的 InterviewContext 对象
     */
    private InterviewContext buildContextForFallback(String sessionId) {
        try {
            // 1. 获取当前会话状态，这是决策的核心
            InterviewSessions session = sessionsMapper.selectById(sessionId);
            if (session == null) {
                log.error("兜底策略失败：无法为会话 {} 找到会话实体。", sessionId);
                return null; // 无法继续
            }

            // 2. 确定当前阶段
            String phaseStr = session.getPhase() == null ? InterviewPhase.PROJECT_DEEP_DIVE.name() : session.getPhase();
            InterviewPhase currentPhase = InterviewPhase.valueOf(phaseStr);

            // 3. 获取当前阶段的对话轮数，这是轮次计数法唯一需要的数据
            int turnsInCurrentPhase = dialogueMapper.countTurnsInPhase(sessionId, currentPhase.name());

            // 4. 构建上下文对象。其他字段（如message, metadataJson）对于轮次计数法不是必需的，
            //    因此可以传入空值或默认值，保证对象能被创建即可。
            return new InterviewContext(
                    "", // message 在此场景下不需要
                    sessionId,
                    Math.toIntExact(session.getUserId()), // 从session对象中获取
                    currentPhase,
                    "", // metadataJson 在此场景下不需要
                    turnsInCurrentPhase
            );
        } catch (Exception e) {
            log.error("构建兜底上下文时发生异常，会话 {}", sessionId, e);
            return null; // 发生任何异常都应安全退出
        }
    }

    /**
     * 最终决策逻辑：结合AI建议和固定规则
     */
    private boolean shouldTransition(TurnCompletionState decision, InterviewContext context) {
        if(decision == null){
            return false;
        }
        if (decision == TurnCompletionState.COMPLETED_MOVE_ON) {
            return true;
        }
        // 轮次上限作为强制转换规则
        if (context.getTurnsInCurrentPhase() + 1 >= 5) { // 比如最多5轮
            log.warn("会话 {} 在阶段 {} 已达5轮，触发强制转换。", context.getSessionId(), context.getCurrentPhase());
            return true;
        }
        return false;
    }
    /**
     * 后端的状态转换决策逻辑
     * @param context 当前对话的上下文
     * @return 是否需要转换到下一阶段
     */
    private boolean isTransitionRequiredByTurnCount(InterviewContext context) {
        InterviewPhase currentPhase = context.getCurrentPhase();
        int turnsInPhase = context.getTurnsInCurrentPhase() + 1; // +1 包括当前刚完成的这一轮

        switch (currentPhase) {
            case PROJECT_DEEP_DIVE:
                // 在项目深挖阶段，提问满3轮后进入下一阶段
                return turnsInPhase >= 3;
            case SKILL_PROBING:
                // 在技能考察阶段，提问满3轮后进入下一阶段
                return turnsInPhase >= 3;
            case BEHAVIORAL_QUESTION:
                // 在行为问题阶段，提问满2轮后进入下一阶段
                return turnsInPhase >= 2;
            case CANDIDATE_QNA:
                // 候选人提问阶段，1轮后就进入总结
                return turnsInPhase >= 1;
            case CLOSING:
                // 总结陈词后，流程结束
                return true;
            default:
                return false;
        }
    }
}
