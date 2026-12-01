package com.datagent.tool.git;

import com.datagent.model.Message;
import com.datagent.tool.AgentTool;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** 读取指定仓库文件的文本原文。 */
@Component
@RequiredArgsConstructor
public final class ReadFileTool implements AgentTool {
    private static final String NAME = "read_file";
    private static final String HELP = "读文件原文";
    /** 读取当前会话环境对应的 Git 快照。 */
    private final GitRepositoryFiles git;

    @Override public String name() { return NAME; }
    @Override public String description() { return HELP; }
    @Override public Map<String, String> parameters() { return GitRepositoryFiles.PARAMETERS; }
    @Override public String parameterType(String field) { return GitRepositoryFiles.OFFSET.equals(field) ? INTEGER : STRING; }
    @Override public Set<String> requiredParameters() { return Set.of(GitRepositoryFiles.PATH); }
    @Override public Map<String, Object> schema() { return GitRepositoryFiles.schema(requiredParameters()); }
    @Override public Supplier<Message> prepare(Call call, JsonNode args) {
        // 注册表已校验必填路径；续读按工具回执提供偏移。
        String path = args.get(GitRepositoryFiles.PATH).asString();
        int offset = GitRepositoryFiles.offset(args);
        return git.prepare(call, args, snapshot -> snapshot.read(path, offset));
    }
}
