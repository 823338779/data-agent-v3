package com.datagent.tool.execution;

import com.datagent.persistence.mapper.ModelingSessionMapper;
import com.datagent.tool.git.ModelingGitRepository;
import com.datagent.tool.git.GitEditExecution;
import com.datagent.tool.git.EditModelFilesTool;
import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.messages.Message;
import com.datagent.persistence.SessionMessage.ToolCall;
import com.datagent.persistence.MemoryRepository;
import com.datagent.persistence.MemoryRepository.Snapshot;
import com.datagent.persistence.SessionStore;

import java.util.List;
import java.util.UUID;

import com.datagent.tool.MemoryTool;
import com.datagent.tool.ToolInvocation;
import java.util.function.Function;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import com.datagent.tool.asset.PlatformAssetClient;
import com.datagent.tool.asset.PlatformAssetTool;
import com.datagent.tool.git.GitRepositoryFiles;
import com.datagent.tool.git.GitRepositoryFiles.BuildVersion;
import com.datagent.tool.git.ListDirectoryTool;
import com.datagent.tool.git.ReadFileTool;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** 负责工具调用的运行状态、回执与事务边界。 */
@Component
@RequiredArgsConstructor
public class ToolExecution {
    /** 定位运行及调用回执，操作对应 Agent 的记忆，序列化运行时失败回执。 */
    private final SessionStore sessions;
    private final MemoryRepository memory;
    private final ObjectMapper json;
    /** 外部读取前后使用短事务，记忆更新及其回执仍在同一事务内保存。 */
    private final TransactionTemplate transactions;
    /** 从会话主键解析任务分支，忽略模型给出的来源。 */
    private final ModelingSessionMapper modelingSessions;
    private final ModelingGitRepository modelingGit;
    /** 写入工具的事务外编排与恢复。 */
    private final GitEditExecution gitEdits;
    /** 按指标平台的生效指针核对资产证据。 */
    private final PlatformAssetClient platform;

    /** 只取成功回执的展示摘要，供最终答复为空时使用。 */
    public String resultSummary(SessionMessage result) {
        if (!Boolean.TRUE.equals(result.success())) return "";
        var summary = json.readTree(result.content()).path(ToolInvocation.SUMMARY);
        return summary.isString() ? summary.asString() : "";
    }

    public UUID verifiedAssetBuild(UUID environmentId) {
        return platform.activeBuild(environmentId);
    }

    /** 以明确给出的框架回调执行单次工具调用。 */
    public SessionMessage invoke(ToolCallback callback, String runId, int assistantSeq, ToolCall call, List<Message> messages,
                          long memoryRevision, Runnable onStart) {
        return invoke(callback.getToolDefinition(), runId, assistantSeq, call, messages, memoryRevision, onStart,
                new BuildVersion(), null, invocation -> callback.call(call.arguments(), invocation.context()));
    }

    /** 框架从已认证会话状态传入的工具归属。 */
    public record Scope(String sessionId, String agentKey, UUID environmentId) {
        static Scope verified(ReadGuard guard, Scope requested) {
            var locked = guard.run();
            Scope active = new Scope(locked.sessionId(), locked.agentKey(), locked.environmentId());
            if (requested != null && !requested.equals(active)) throw new IllegalStateException("工具归属与运行不一致");
            return requested == null ? active : requested;
        }
    }

    public SessionMessage invoke(ToolDefinition definition, String runId, int assistantSeq, ToolCall call, List<Message> messages,
                          long memoryRevision, Runnable onStart, BuildVersion version, Scope requested,
                          Function<ToolInvocation, String> nativeCall) {
        if (!definition.name().equals(call.name())) throw new IllegalArgumentException("工具定义与调用名不一致");
        boolean editing = EditModelFilesTool.NAME.equals(call.name());
        boolean asset = PlatformAssetTool.isPlatform(call.name());
        if (editing || asset || ListDirectoryTool.NAME.equals(call.name()) || ReadFileTool.NAME.equals(call.name())) {
            // 外部读取可安全重复；在取数前和提交回执前各自核对运行和已提交回执。
            ReadGuard guard = transactions.execute(tx -> check(runId, assistantSeq, call));
            Scope binding = Scope.verified(guard, requested);
            if (guard.result() != null && !(editing && gitEdits.provisional(guard.result()))) return guard.result();
            Object scope = asset
                    ? new PlatformAssetTool.Scope(binding.sessionId(), binding.environmentId(), version)
                    : new GitRepositoryFiles.Scope(binding.environmentId(), version);
            if (editing) {
                scope = new EditModelFilesTool.Scope(modelingSessions.binding(binding.sessionId()),runId,assistantSeq,gitEdits);
            } else if (binding.environmentId() == null && !asset) {
                scope = new GitRepositoryFiles.ModelingScope(modelingSessions.binding(binding.sessionId()), modelingGit);
            }
            ToolInvocation invocation = new ToolInvocation(call, scope, messages, json, onStart);
            SessionMessage result = invocation.execute(definition, nativeCall);
            return transactions.execute(tx -> {
                SessionMessage existing = check(runId, assistantSeq, call).result();
                if (existing != null) return editing && gitEdits.provisional(existing) ? result : existing;
                sessions.append(runId, result);
                return result;
            });
        }
        return transactions.execute(tx -> invokeLocal(definition, runId, assistantSeq, call, messages, memoryRevision, onStart, requested, nativeCall));
    }

    private record ReadGuard(SessionStore.ToolRunGuard run, SessionMessage result) {}

    private ReadGuard check(String runId, int assistantSeq, ToolCall call) {
        SessionStore.ToolRunGuard guard = sessions.lockToolRun(runId);
        SessionMessage existing = sessions.recordedToolResult(runId, assistantSeq, call);
        if (existing == null && !guard.active()) throw new IllegalStateException("运行已结束");
        return new ReadGuard(guard, existing);
    }

    private SessionMessage invokeLocal(ToolDefinition definition, String runId, int assistantSeq, ToolCall call, List<Message> messages,
                                long memoryRevision, Runnable onStart, Scope requested, Function<ToolInvocation, String> nativeCall) {
        ReadGuard checked = check(runId, assistantSeq, call);
        Scope binding = Scope.verified(checked, requested);
        if (checked.result() != null) return checked.result();

        // 工具只接收已绑定归属的入口；执行和追加回执在同一事务内完成。
        ToolInvocation invocation = new ToolInvocation(call, bindMemory(binding.agentKey(), memoryRevision), messages, json, onStart);
        SessionMessage result = invocation.execute(definition, nativeCall);
        sessions.append(runId, result);
        return result;
    }

    private MemoryTool.Store bindMemory(String owner, long memoryRevision) {
        return new MemoryTool.Store() {
            @Override public long requestRevision() { return memoryRevision; }
            @Override public Snapshot read() { return memory.read(owner); }
            @Override public Snapshot readForUpdate() { return memory.locked(owner); }
            @Override public boolean update(long revision, String content) {
                return memory.update(owner, revision, content);
            }
        };
    }

}
