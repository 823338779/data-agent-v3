package com.datagent.tool.git;

import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.datagent.persistence.SessionStore.Binding;
import com.datagent.tool.ToolInputException;
import com.datagent.tool.ToolInvocation;
import java.util.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** 一次调用写入整批模型文件。运行身份和写入目的地由服务端注入。 */
@Component
public class EditModelFilesTool {
    public static final String NAME = "edit_model_files", SHA = "expectedSha", CHANGES = "changes";
    /** 给模型示范嵌套 JSON 的实际形状，重试时用文件回执中的值替换示例。 */
    public static final String REPLACE_EXAMPLE = """
            替换示例 {"expectedSha":"读取的完整提交号","changes":[{"op":"replace","path":"models/example.yml","oldText":"旧名称","newText":"新名称"}]}
            """.strip();
    private static final String OP = "op", PATH = "path", OLD = "oldText", NEW = "newText", CONTENT = "content";
    private static final Set<String> CREATE_FIELDS = Set.of(OP,PATH,CONTENT), REPLACE_FIELDS = Set.of(OP,PATH,OLD,NEW);
    /** 对模型公开的参数包含两种编辑操作，实际必填组合按 op 校验。 */
    private static final String INPUT_SCHEMA = """
            {
              "type":"object", "required":["expectedSha","changes"], "additionalProperties":false,
              "properties":{
                "expectedSha":{"type":"string"},
                "changes":{"type":"array","items":{
                  "type":"object","required":["op","path"],"additionalProperties":false,
                  "properties":{
                    "op":{"type":"string","enum":["create","replace"]},"path":{"type":"string"},
                    "content":{"type":"string"},"oldText":{"type":"string"},"newText":{"type":"string"}
                  }
                }}
              }
            }
            """;
    private static final String HELP = "创建或精确替换 models/ 下的 YAML，整批推送。" + REPLACE_EXAMPLE;

    /** 执行前由运行器校验的会话与调用身份。 */
    public record Scope(Binding binding,String runId,int seq,GitEditExecution execution) {}

    public ToolCallback callback() {
        // 框架负责传入嵌套 JSON 和当前调用上下文，编辑与断点恢复共用同一解析规则。
        return FunctionToolCallback.builder(NAME, this::edit).description(HELP)
                .toolCallResultConverter(new ToolInvocation.ReceiptConverter())
                .inputType(JsonNode.class).inputSchema(INPUT_SCHEMA).build();
    }

    static List<ModelFileEdits.Change> changes(JsonNode args) {
        List<ModelFileEdits.Change> changes = new ArrayList<>();
        for (JsonNode node : args.path(CHANGES)) {
            boolean create = ModelFileEdits.CREATE.equals(node.path(OP).asString());
            if ((!create && !ModelFileEdits.REPLACE.equals(node.path(OP).asString())) ||
                    !new HashSet<>(node.propertyNames()).equals(create ? CREATE_FIELDS : REPLACE_FIELDS))
                throw new ToolInputException("每项必须为 create(path,content) 或 replace(path,oldText,newText)");
            for (JsonNode value : node) if (!value.isString()) throw new ToolInputException("变更字段必须为字符串");
            changes.add(new ModelFileEdits.Change(node.path(OP).asString(),node.path(PATH).asString(),
                    node.path(CONTENT).asString(null),node.path(OLD).asString(null),node.path(NEW).asString(null)));
        }
        if (changes.isEmpty()) throw new ToolInputException("未提供文件变更");
        return List.copyOf(changes);
    }

    private ToolResultPart edit(JsonNode args, ToolContext context) {
        ToolInvocation call = ToolInvocation.from(context);
        if (!(call.scope() instanceof Scope scope) || scope.binding() == null) throw new SecurityException();
        String sha = args.path(SHA).asString();
        if (!ModelingGitRepository.HASH.matcher(sha).matches()) throw new ToolInputException("expectedSha 必须是读取到的完整提交号");
        List<ModelFileEdits.Change> changes = changes(args);
        // 整批结构与会话权限确认后才发布开始事件。
        call.started();
        return scope.execution().execute(scope, call, sha, changes);
    }
}
