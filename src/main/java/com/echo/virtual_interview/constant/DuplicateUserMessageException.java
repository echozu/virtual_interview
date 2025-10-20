package com.echo.virtual_interview.constant;

public class DuplicateUserMessageException extends RuntimeException {
    public DuplicateUserMessageException(String message) {
        super(message);
    }
}