package com.dataagent.model.git;

import java.util.List;
import lombok.Getter;
import lombok.experimental.Accessors;

public final class GitRepositoryException extends RuntimeException {
    @Getter
    @Accessors(fluent = true)
    private final String code;
    @Getter
    @Accessors(fluent = true)
    private final List<String> missingFields;

    public GitRepositoryException(String code, String message) {
        this(code, message, List.of());
    }

    public GitRepositoryException(String code, String message, List<String> missingFields) {
        super(message);
        this.code = code;
        this.missingFields = List.copyOf(missingFields);
    }

    public GitRepositoryException(List<String> missing) {
        this("MISSING_REMOTE_INFO", "请向用户询问以下缺失信息：" + String.join("、", missing) + "。获得信息后再调用工具。", missing);
    }
}
