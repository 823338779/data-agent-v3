package com.datagent.tool.git;

import com.datagent.model.Message;
import com.datagent.persistence.SessionStore.Binding;
import com.datagent.tool.AgentTool;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;

/** 一次调用写入整批模型文件。运行身份和写入目的地由服务端注入。 */
public class EditModelFilesTool implements AgentTool {
    public static final String NAME = "edit_model_files", SHA = "expectedSha", CHANGES = "changes";
    /** 给模型示范嵌套 JSON 的实际形状，重试时用文件回执中的值替换示例。 */
    public static final String REPLACE_EXAMPLE = """
            替换示例 {"expectedSha":"读取的完整提交号","changes":[{"op":"replace","path":"models/example.yml","oldText":"旧名称","newText":"新名称"}]}
            """.strip();
    private static final String OP = "op", PATH = "path", OLD = "oldText", NEW = "newText", CONTENT = "content";
    private static final Set<String> CREATE_FIELDS = Set.of(OP,PATH,CONTENT), REPLACE_FIELDS = Set.of(OP,PATH,OLD,NEW);
    /** 执行前由运行器校验的会话与调用身份。 */
    public record Scope(Binding binding,String runId,int seq,GitEditExecution execution) implements Context {}
    /** 建模专属 Bean 仅由注册表显式装配，通用工具集合仍可直接注入问答组件。 */
    @Configuration(proxyBeanMethods = false)
    static class Registration {
        @Bean(defaultCandidate = false)
        EditModelFilesTool modelingEditor() { return new EditModelFilesTool(); }
    }

    @Override public String name() { return NAME; }
    @Override public boolean available(boolean modeling) { return modeling; }
    @Override public String description() { return "创建或精确替换 models/ 下的 YAML，整批推送。" + REPLACE_EXAMPLE; }
    @Override public Map<String,String> parameters() { return Map.of(SHA,"读取时返回的提交号",CHANGES,"有序变更列表"); }
    @Override public String parameterType(String field) { return CHANGES.equals(field) ? ARRAY : STRING; }
    @Override public String arrayItemType(String field) { return OBJECT; }
    @Override public Map<String,Object> schema() {
        Map<String,Object> string = Map.of(TYPE,STRING);
        Map<String,Object> operation = Map.of(TYPE,OBJECT,PROPERTIES,Map.of(OP,Map.of(TYPE,STRING,"enum",List.of(ModelFileEdits.CREATE,ModelFileEdits.REPLACE)),
                PATH,string,CONTENT,string,OLD,string,NEW,string), REQUIRED,List.of(OP,PATH),ADDITIONAL,false);
        return Map.of(TYPE,OBJECT,PROPERTIES,Map.of(SHA,string,CHANGES,Map.of(TYPE,ARRAY,ITEMS,operation)),REQUIRED,List.of(SHA,CHANGES),ADDITIONAL,false);
    }

    static List<ModelFileEdits.Change> changes(JsonNode args) {
        List<ModelFileEdits.Change> changes = new ArrayList<>();
        for (JsonNode node : args.path(CHANGES)) {
            boolean create = ModelFileEdits.CREATE.equals(node.path(OP).asString());
            if ((!create && !ModelFileEdits.REPLACE.equals(node.path(OP).asString())) ||
                    !new HashSet<>(node.propertyNames()).equals(create ? CREATE_FIELDS : REPLACE_FIELDS))
                throw new InputError("每项必须为 create(path,content) 或 replace(path,oldText,newText)");
            for (JsonNode value : node) if (!value.isString()) throw new InputError("变更字段必须为字符串");
            changes.add(new ModelFileEdits.Change(node.path(OP).asString(),node.path(PATH).asString(),
                    node.path(CONTENT).asString(null),node.path(OLD).asString(null),node.path(NEW).asString(null)));
        }
        if (changes.isEmpty()) throw new InputError("未提供文件变更");
        return List.copyOf(changes);
    }

    @Override public Supplier<Message> prepare(Call call,JsonNode args) {
        if (!(call.context() instanceof Scope scope) || scope.binding()==null) throw new SecurityException();
        String sha = args.path(SHA).asString();
        if (!ModelingGitRepository.HASH.matcher(sha).matches()) throw new InputError("expectedSha 必须是读取到的完整提交号");
        List<ModelFileEdits.Change> changes = changes(args);
        return () -> scope.execution().execute(scope,call,sha,changes);
    }
}
