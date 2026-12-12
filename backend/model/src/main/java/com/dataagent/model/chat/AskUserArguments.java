package com.dataagent.model.chat;

import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record AskUserArguments(String question, @ToolParam(required = false) List<String> options) { }
