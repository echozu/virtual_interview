package com.echo.virtual_interview.constant;

// InterviewPhase.java
public enum InterviewPhase {
    // 技术评估阶段
    PROJECT_DEEP_DIVE,   // 1. 项目经历深挖
    SKILL_PROBING,       // 2. 核心技能考察
    BEHAVIORAL_QUESTION, // 3. 行为与软技能

    // 收尾阶段
    CANDIDATE_QNA,       // 4. 候选人提问
    CLOSING,             // 5. 总结与结束
    COMPLETED;           // 6. 已完成（最终状态）



    /**
     * 获取序列中的下一个阶段
     * @return 下一个阶段，如果是最后一个则返回 COMPLETED
     */
    public InterviewPhase next() {
        switch (this) {
            case PROJECT_DEEP_DIVE:
                return SKILL_PROBING;
            case SKILL_PROBING:
                return BEHAVIORAL_QUESTION;
            case BEHAVIORAL_QUESTION:
                return CANDIDATE_QNA;
            case CANDIDATE_QNA:
                return CLOSING;
            case CLOSING:
                return COMPLETED;
            default:
                return COMPLETED;
        }
    }
}