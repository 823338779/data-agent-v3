package com.dataagent.app.knowledge;

import lombok.Getter;

@Getter
public class FeishuReadException extends RuntimeException {
    private final String code;

    public FeishuReadException(String code, String message) {
        super(message);
        this.code = code;
    }
}
