package com.metricplatform.runtimeimpl.persistence;

import java.time.Instant;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 最近会话列表中的一项，用于定位会话及展示标题和活动时间。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConversationSummary {
    /** 客户端分配的会话标识，在多次提问间保持一致。 */
    private String sessionId;
    /** 由首条提问生成的列表标题。 */
    private String title;
    /** 会话最近一次更新的时间，用于最近会话排序。 */
    private Instant updatedAt;

    /** 合并提问中的空白，按 Unicode 码点截取前 28 个字符作为标题。 */
    public static String titleFrom(String question) {
        String title = question.strip().replaceAll("\\s+", " ");
        int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 28));
        return title.substring(0, end);
    }
}
