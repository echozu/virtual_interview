package com.echo.virtual_interview.constant;// TurnCompletionState.java (这是一个新的枚举)

public enum TurnCompletionState {
    /**
     * 当前话题已充分讨论，可以进入下一阶段。
     */
    COMPLETED_MOVE_ON,

    /**
     * 候选人回答质量不错，但当前话题仍有深挖空间，继续追问。
     */
    CONTINUE_CURRENT_TOPIC,

    /**
     * 候选人回答不清晰或无效，需要重复或澄清问题。
     */
    INVALID_ANSWER_REPEAT_QUESTION;
}