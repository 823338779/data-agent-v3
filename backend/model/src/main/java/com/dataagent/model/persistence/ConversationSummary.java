package com.dataagent.model.persistence;

import com.dataagent.model.git.GitRepositoryBranch;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 最近会话列表中的一项，包含会话锁定的仓库和分支。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConversationSummary {
    /** 客户端分配的会话标识，在多次提问间保持一致。 */
    private String sessionId;
    /** 默认由首条提问生成，可手动修改的列表标题。 */
    private String title;
    /** 会话最近一次更新的时间，用于最近会话排序。 */
    private Instant updatedAt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private GitRepositoryBranch gitBranch;

    public ConversationSummary(String sessionId, String title, Instant updatedAt) {
        this(sessionId, title, updatedAt, null);
    }

    /** 合并提问中的空白，按 Unicode 码点截取前 28 个字符作为标题。 */
    public static String titleFrom(String question) {
        String title = question.strip().replaceAll("\\s+", " ");
        int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 28));
        return title.substring(0, end);
    }
}
