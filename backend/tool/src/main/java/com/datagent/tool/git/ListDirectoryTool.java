package com.datagent.tool.git;

import com.datagent.model.Message;
import com.datagent.tool.AgentTool;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** 列出指定目录的直接子项，首次浏览从根目录开始。 */
@Component
@RequiredArgsConstructor
public final class ListDirectoryTool implements AgentTool {
    private static final String NAME = "list_directory";
    private static final String HELP = "列目录，根目录传 {}";
    private static final String ROOT = "";
    /** 读取当前会话环境对应的 Git 快照。 */
    private final GitRepositoryFiles git;

    @Override public String name() { return NAME; }
    @Override public String description() { return HELP; }
    @Override public Map<String, String> parameters() { return GitRepositoryFiles.PARAMETERS; }
    @Override public String parameterType(String field) { return GitRepositoryFiles.OFFSET.equals(field) ? INTEGER : STRING; }
    @Override public Set<String> requiredParameters() { return Set.of(); }
    @Override public Map<String, Object> schema() { return GitRepositoryFiles.schema(requiredParameters()); }
    @Override public Supplier<Message> prepare(Call call, JsonNode args) {
        // 省略路径时从根目录开始。
        String path = args.path(GitRepositoryFiles.PATH).asString(ROOT);
        int offset = GitRepositoryFiles.offset(args);
        return git.prepare(call, args, snapshot -> snapshot.list(path, offset));
    }
}
