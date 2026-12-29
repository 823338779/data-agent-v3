package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitEditArguments;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 在当前修改集中新增、替换或删除文件。 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public final class GitEditTool extends AbstractGiteaTool<GitEditArguments, GitChangeSetResponse> {
    static final String NAME = "git_edit";

    private static final String CREATE = """
            新建时一次写入完整文件，例如 {"newText":"select 1 as id\\n","operation":"create","path":"models/example.sql"}。
            """;
    private static final String REPLACE = """
            替换时 oldText 必须唯一匹配，例如 {"oldText":"1 as id","newText":"2 as id","operation":"replace","path":"models/example.sql"}。
            """;
    private static final String CORRECTION = "请在原路径补齐参数，不要原样重试或创建探测文件。";
    private static final String BASE_SCHEMA = JsonSchemaGenerator.generateForType(GitEditArguments.class);
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("编辑当前草稿中的一个 UTF-8 文件，不提交远端。\n" + CREATE + REPLACE
                    + "删除整个文件只传 operation=delete 和 path。缺参时" + CORRECTION)
            .inputSchema(inputSchema()).build();
    private static final ToolDefinition RETRY_CREATE = retryDefinition("create", CREATE);
    private static final ToolDefinition RETRY_REPLACE = retryDefinition("replace", REPLACE);
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;
    // 每次 Agent 执行独享一个工具实例，缺参只影响该实例下一次编辑的提示。
    private ToolDefinition nextEditDefinition = DEFINITION;

    public GitEditTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    private static String inputSchema() {
        JsonMapper json = JsonMapper.shared();
        ObjectNode schema = json.readTree(BASE_SCHEMA).asObject();
        schema.setAll(json.readTree("""
                {
                  "if": {"properties": {"operation": {"const": "create"}}},
                  "then": {"required": ["newText"]},
                  "else": {
                    "if": {"properties": {"operation": {"const": "replace"}}},
                    "then": {"required": ["oldText", "newText"]}
                  }
                }
                """).asObject());
        return schema.toString();
    }

    /** 只读取顶层 required 的模型也能看到这次操作需要的全部字段。 */
    private static ToolDefinition retryDefinition(String operation, String example) {
        ObjectNode schema = JsonMapper.shared().readTree(BASE_SCHEMA).asObject();
        ObjectNode fields = schema.get("properties").asObject();
        if ("create".equals(operation)) fields.remove("oldText");
        fields.get("operation").asObject().put("description", "补齐上次 " + operation + " 的参数。")
                .putArray("enum").add(operation);
        schema.set("required", JsonMapper.shared().valueToTree(fields.propertyNames()));
        return ToolDefinition.builder().name(NAME).description("上次编辑缺参，未写入草稿。" + CORRECTION + "\n" + example)
                .inputSchema(schema.toString()).build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return nextEditDefinition;
    }

    @Override
    protected GitEditArguments parse(String input) {
        return GitArgumentReader.read(input, GitEditArguments.class, NAME);
    }

    @Override
    public GitChangeSetResponse execute(GitEditArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        nextEditDefinition = DEFINITION;
        try {
            return changeSetService.edit(gitToolContext.sessionId(), gitToolContext.repository(repositoryFactory),
                    input.path(), input.operation(), input.oldText(), input.newText());
        } catch (GitRepositoryException failure) {
            if ("INVALID_ARGUMENT".equals(failure.code()) && !failure.missingFields().isEmpty()) {
                nextEditDefinition = "create".equals(input.operation()) ? RETRY_CREATE : RETRY_REPLACE;
            }
            throw failure;
        }
    }
}
