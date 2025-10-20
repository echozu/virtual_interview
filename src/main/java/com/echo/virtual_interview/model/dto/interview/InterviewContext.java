package com.echo.virtual_interview.model.dto.interview;

import com.echo.virtual_interview.constant.InterviewPhase;
import lombok.AllArgsConstructor;
import lombok.Data;

// 辅助DTO，用于在响应式流中传递上下文
@Data
@AllArgsConstructor
public class InterviewContext {
    private String message;
    private String sessionId;
    private Integer userId;
    private InterviewPhase currentPhase;
    private String metadataJson;
    private int turnsInCurrentPhase;
}