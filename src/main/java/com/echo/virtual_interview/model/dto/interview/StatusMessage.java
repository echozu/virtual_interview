package com.echo.virtual_interview.model.dto.interview;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 面试状态消息DTO，用于向前端推送实时状态
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class StatusMessage {
    
    /**
     * 状态类型
     * - thinking: AI正在思考
     * - generating: AI正在生成回复
     * - analyzing: AI正在分析回答
     * - completed: 处理完成
     * - error: 发生错误
     */
    private String type;
    
    /**
     * 状态描述信息
     */
    private String message;
    
    /**
     * 时间戳
     */
    private Long timestamp;
    
    /**
     * 额外数据（可选）
     */
    private Object data;
    
    public StatusMessage(String type, String message, Long timestamp) {
        this.type = type;
        this.message = message;
        this.timestamp = timestamp;
    }
    
    public static StatusMessage thinking() {
        return new StatusMessage("thinking", "AI面试官正在思考...", System.currentTimeMillis());
    }
    
    public static StatusMessage generating() {
        return new StatusMessage("generating", "AI面试官正在生成回复...", System.currentTimeMillis());
    }
    
    public static StatusMessage analyzing() {
        return new StatusMessage("analyzing", "正在分析您的回答...", System.currentTimeMillis());
    }
    
    public static StatusMessage completed() {
        return new StatusMessage("completed", "处理完成", System.currentTimeMillis());
    }
    
    public static StatusMessage error(String errorMsg) {
        return new StatusMessage("error", errorMsg, System.currentTimeMillis());
    }
}

