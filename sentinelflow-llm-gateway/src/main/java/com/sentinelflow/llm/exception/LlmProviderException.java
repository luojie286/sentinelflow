package com.sentinelflow.llm.exception;

import lombok.Getter;

@Getter
public class LlmProviderException extends RuntimeException {
    private final int statusCode;
    private final boolean rateLimited;
    private final boolean timeout;

    public LlmProviderException(String message, int statusCode, boolean rateLimited, boolean timeout) {
        super(message);
        this.statusCode = statusCode;
        this.rateLimited = rateLimited;
        this.timeout = timeout;
    }

    public LlmProviderException(String message, Throwable cause, boolean timeout) {
        super(message, cause);
        this.statusCode = timeout ? 504 : 500;
        this.rateLimited = false;
        this.timeout = timeout;
    }
}
