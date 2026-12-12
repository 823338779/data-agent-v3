package com.dataagent.model.chat;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record AskUserArguments(
        @ToolParam(description = "需要用户回答的具体问题，至少包含一个非空白字符。")
        @Schema(pattern = "\\S")
        String question,
        @ToolParam(required = false, description = "按展示顺序提供候选答案，每项为一段文本。开放式提问时省略。")
        List<String> options) { }
