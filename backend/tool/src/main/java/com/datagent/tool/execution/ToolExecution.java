package com.datagent.tool.execution;

import com.datagent.persistence.mapper.ModelingSessionMapper;
import com.datagent.tool.git.ModelingGitRepository;
import com.datagent.tool.git.GitEditExecution;
import com.datagent.tool.git.EditModelFilesTool;
import com.datagent.model.Message;
import com.datagent.model.Message.ToolCall;
import com.datagent.persistence.MemoryRepository;
import com.datagent.persistence.MemoryRepository.Snapshot;
import com.datagent.persistence.SessionStore;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.datagent.tool.MemoryTool;
import com.datagent.tool.AgentTool;
import com.datagent.tool.ToolRegistry;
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
    private static final String CODE = "code", MESSAGE = "message", DEFERRED = "DEFERRED";
    /** 定位运行及调用回执，操作对应 Agent 的记忆，序列化运行时失败回执。 */
    private final SessionStore sessions;
    private final MemoryRepository memory;
    private final ToolRegistry tools;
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

    public UUID verifiedAssetBuild(UUID environmentId) {
        return platform.activeBuild(environmentId);
    }

    public Message invoke(String runId, int assistantSeq, ToolCall call, List<Message> messages, long memoryRevision, Runnable onStart) {
        return invoke(runId, assistantSeq, call, messages, memoryRevision, onStart, new BuildVersion());
    }

    public Message invoke(String runId, int assistantSeq, ToolCall call, List<Message> messages, long memoryRevision,
                          Runnable onStart, BuildVersion version) {
        return invoke(runId, assistantSeq, call, messages, memoryRevision, onStart, version, null);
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

    public Message invoke(String runId, int assistantSeq, ToolCall call, List<Message> messages, long memoryRevision,
                          Runnable onStart, BuildVersion version, Scope requested) {
        AgentTool tool = tools.find(call.name());
        if (tool instanceof EditModelFilesTool || tool instanceof PlatformAssetTool || tool instanceof ListDirectoryTool || tool instanceof ReadFileTool) {
            // 外部读取可安全重复；在取数前和提交回执前各自核对运行和已提交回执。
            ReadGuard guard = transactions.execute(tx -> check(runId, assistantSeq, call));
            Scope binding = Scope.verified(guard, requested);
            boolean editing = tool instanceof EditModelFilesTool;
            if (guard.result() != null && !(editing && gitEdits.provisional(guard.result()))) return guard.result();
            AgentTool.Context scope = tool instanceof PlatformAssetTool
                    ? new PlatformAssetTool.Scope(binding.sessionId(), binding.environmentId(), version)
                    : new GitRepositoryFiles.Scope(binding.environmentId(), version);
            if (tool instanceof EditModelFilesTool) {
                scope = new EditModelFilesTool.Scope(modelingSessions.binding(binding.sessionId()),runId,assistantSeq,gitEdits);
            } else if (binding.environmentId() == null && !(tool instanceof PlatformAssetTool)) {
                scope = new GitRepositoryFiles.ModelingScope(modelingSessions.binding(binding.sessionId()), modelingGit);
            }
            Message result = tools.prepare(call, scope, messages, onStart).get();
            return transactions.execute(tx -> {
                Message existing = check(runId, assistantSeq, call).result();
                if (existing != null) return editing && gitEdits.provisional(existing) ? result : existing;
                sessions.append(runId, result);
                return result;
            });
        }
        return transactions.execute(tx -> invokeLocal(runId, assistantSeq, call, messages, memoryRevision, onStart, requested));
    }

    private record ReadGuard(SessionStore.ToolRunGuard run, Message result) {}

    private ReadGuard check(String runId, int assistantSeq, ToolCall call) {
        SessionStore.ToolRunGuard guard = sessions.lockToolRun(runId);
        Message existing = sessions.recordedToolResult(runId, assistantSeq, call);
        if (existing == null && !guard.active()) throw new IllegalStateException("运行已结束");
        return new ReadGuard(guard, existing);
    }

    private Message invokeLocal(String runId, int assistantSeq, ToolCall call, List<Message> messages,
                                long memoryRevision, Runnable onStart, Scope requested) {
        ReadGuard checked = check(runId, assistantSeq, call);
        Scope binding = Scope.verified(checked, requested);
        if (checked.result() != null) return checked.result();
        SessionStore.ToolRunGuard guard = checked.run();

        // 工具只接收已绑定归属的入口；执行和追加回执在同一事务内完成。
        Message result;
        AgentTool.Call invocation = new AgentTool.Call(call, bindMemory(binding.agentKey(), guard.pending(), memoryRevision), messages, json);
        try {
            result = tools.prepare(invocation, onStart).get();
        } catch (MemoryWriteDeferred deferred) {
            result = invocation.failed(Map.of(CODE, DEFERRED, MESSAGE, "有新补充，取件后再处理记忆。"));
        }
        sessions.append(runId, result);
        return result;
    }

    private MemoryTool.Store bindMemory(String owner, boolean pending, long memoryRevision) {
        return new MemoryTool.Store() {
            @Override public long requestRevision() { return memoryRevision; }
            @Override public Snapshot read() { return memory.read(owner); }
            @Override public Snapshot readForUpdate() {
                if (pending) throw new MemoryWriteDeferred();
                return memory.locked(owner);
            }
            @Override public boolean update(long revision, String content) {
                return memory.update(owner, revision, content);
            }
        };
    }

    /** 等待补充消息并入上下文后，再由模型决定是否写入。 */
    private static final class MemoryWriteDeferred extends RuntimeException {}
}
