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

/** 读取指定仓库文件的文本原文。 */
@Component
@RequiredArgsConstructor
public final class ReadFileTool {
    public static final String NAME = "read_file";
    private static final String HELP = "读文件原文";
    /** 读取当前会话环境对应的 Git 快照。 */
    private final GitRepositoryFiles git;

    public ToolCallback callback(boolean modeling) {
        // 仅建模签名包含可选的提交号。
        return ToolCallbacks.from(modeling ? this : new Environment())[0];
    }

    @Tool(name = NAME, description = HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
    public ToolResultPart read(@ToolParam(description = GitRepositoryFiles.PATH_HELP) String path,
                        @ToolParam(required = false, description = GitRepositoryFiles.OFFSET_HELP) BigInteger offset,
                        @ToolParam(required = false, description = GitRepositoryFiles.COMMIT_HELP) String commitSha,
                        ToolContext context) {
        // 使用前一页的偏移继续读取同一文件。
        int start = GitRepositoryFiles.validate(path, offset, true);
        return git.read(ToolInvocation.from(context), commitSha, start, snapshot -> snapshot.read(path, start));
    }

    private final class Environment {
        @Tool(name = NAME, description = HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
        public ToolResultPart read(@ToolParam String path, @ToolParam(required = false) BigInteger offset, ToolContext context) {
            return ReadFileTool.this.read(path, offset, null, context);
        }
    }
}
