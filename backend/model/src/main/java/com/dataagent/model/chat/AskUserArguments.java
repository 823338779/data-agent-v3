package com.dataagent.model.chat;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record AskUserArguments(
        @ToolParam(description = "需要用户回答的具体问题，至少包含一个非空白字符。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String question,
        @ToolParam(required = false, description = "按展示顺序提供快捷回复，用户也可以自行回答或追问。")
        List<String> options) { }
