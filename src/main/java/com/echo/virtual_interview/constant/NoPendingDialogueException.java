package com.echo.virtual_interview.constant;

/**
 * 自定义异常，当没有待处理的对话轮次时抛出。
 * 用于优雅地处理重复的用户消息请求。
 */
public class NoPendingDialogueException extends RuntimeException {
    public NoPendingDialogueException(String message) {
        super(message);
    }
}