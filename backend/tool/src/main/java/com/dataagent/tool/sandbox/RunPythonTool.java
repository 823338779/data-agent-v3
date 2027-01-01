package com.dataagent.tool.sandbox;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.sandbox.RunPythonArguments;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.tool.AbstractTool;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

@Component
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public final class RunPythonTool extends AbstractTool<RunPythonArguments, SandboxResult> {
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,100}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("run_python")
            .description("在独立 Python 3.12 沙箱中同步执行脚本，返回标准输出、错误输出和文件下载链接。"
                    + "当前工作目录 /workspace 在同一会话内持久化保存，跨轮次共享文件；脚本中途失败时，已生效的文件修改或删除会保留。"
                    + "写入 /work/output 顶层的文件会生成下载链接，最多 10 个，单个 10 MiB，合计 20 MiB。")
            .inputSchema(JsonSchemaGenerator.generateForType(RunPythonArguments.class)).build();
    private final SandboxExecutor executor;

    public RunPythonTool(SandboxExecutor executor) {
        this.executor = executor;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    protected SandboxResult executeInput(String input, ToolContext context) {
        account(context);
        return super.executeInput(input, context);
    }

    private static AccountToolContext account(ToolContext context) {
        if (context == null || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account)) {
            throw new IllegalArgumentException("请登录后执行 Python 脚本。");
        }
        return account;
    }

    private static String sessionId(ToolContext context) {
        Object value = context.getContext().get(AgentTool.SESSION_ID);
        if (!(value instanceof String session) || !SESSION_ID_PATTERN.matcher(session).matches()) {
            throw new IllegalArgumentException("缺少有效的会话标识，无法挂载会话工作区。");
        }
        return session;
    }

    @Override
    protected RunPythonArguments parse(String input) {
        JsonNode args = JSON.readTree(input);
        if (!args.isObject() || args.size() != 1 || !args.path("code").isString()) {
            throw new IllegalArgumentException("只接受字符串参数 code。");
        }
        return new RunPythonArguments(args.get("code").asString());
    }

    @Override
    public SandboxResult execute(RunPythonArguments input, ToolContext context) {
        AccountToolContext account = account(context);
        String session = sessionId(context);
        String code = input.code();
        if (code.isBlank() || code.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw new IllegalArgumentException("脚本不能为空，UTF-8 长度上限为 64 KiB。");
        }
        return executor.execute(account.userId(), session, code);
    }
}
