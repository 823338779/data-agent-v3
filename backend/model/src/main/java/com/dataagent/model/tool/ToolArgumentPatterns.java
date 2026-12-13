package com.dataagent.model.tool;

public final class ToolArgumentPatterns {
    /** 模型按整串匹配时，允许前后空白和多行文本，同时要求至少一个非空白字符。 */
    public static final String NON_BLANK = "^\\s*\\S[\\s\\S]*$";

    private ToolArgumentPatterns() {}
}
