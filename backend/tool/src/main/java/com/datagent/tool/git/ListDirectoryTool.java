package com.datagent.tool.git;

import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.datagent.tool.ToolInvocation;
import java.math.BigInteger;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 列出指定目录的直接子项，首次浏览从根目录开始。 */
@Component
@RequiredArgsConstructor
public final class ListDirectoryTool {
    public static final String NAME = "list_directory";
    private static final String HELP = "列目录，根目录传 {}", MODELING_HELP = "列目录，读取根目录时省略 path";
    private static final String ROOT = "";
    /** 读取当前会话环境对应的 Git 快照。 */
    private final GitRepositoryFiles git;

    public ToolCallback callback(boolean modeling) {
        // 环境问答与建模会话分别从对应的方法签名生成工具契约。
        return ToolCallbacks.from(modeling ? this : new Environment())[0];
    }

    @Tool(name = NAME, description = MODELING_HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
    public ToolResultPart list(@ToolParam(required = false, description = GitRepositoryFiles.PATH_HELP) String path,
                        @ToolParam(required = false, description = GitRepositoryFiles.OFFSET_HELP) BigInteger offset,
                        @ToolParam(required = false, description = GitRepositoryFiles.COMMIT_HELP) String commitSha,
                        ToolContext context) {
        // 首次读取可省略路径和偏移，建模续页由仓库服务核对提交号。
        String directory = path == null ? ROOT : path;
        int start = GitRepositoryFiles.validate(directory, offset, false);
        return git.read(ToolInvocation.from(context), commitSha, start, snapshot -> snapshot.list(directory, start));
    }

    private final class Environment {
        @Tool(name = NAME, description = HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
        public ToolResultPart list(@ToolParam(required = false) String path, @ToolParam(required = false) BigInteger offset,
                            ToolContext context) {
            return ListDirectoryTool.this.list(path, offset, null, context);
        }
    }
}
