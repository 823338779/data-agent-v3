package com.datagent.tool.git;

import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.datagent.persistence.SessionStore;
import com.datagent.persistence.SessionStore.Binding;
import com.datagent.persistence.mapper.GitEditMapper;
import com.datagent.persistence.mapper.GitEditMapper.Entry;
import com.datagent.tool.ToolInputException;
import com.datagent.tool.ToolInvocation;
import com.datagent.tool.git.EditModelFilesTool.Scope;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static com.datagent.persistence.mapper.GitEditMapper.*;

/** 在数据库准备、远端比较推送、数据库确认三个阶段之间恢复原调用。 */
@Component
@RequiredArgsConstructor
public class GitEditExecution {
    private static final String STATE="state", SHA="commitSha", PATHS="paths", CODE="code", HEAD="currentSha",
            UNKNOWN="PUSH_UNCONFIRMED", LAST="lastConfirmedSha";
    /** 单次工具操作的持久记录及原文。 */
    private final GitEditMapper edits;
    /** 核验运行有效性与原助手消息。 */
    private final SessionStore sessions;
    /** 网络操作全部在数据库事务外。 */
    private final ModelingGitRepository git;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** 网络超时回执只标记一次观察；重放时读取同一操作的最新状态。 */
    public boolean provisional(SessionMessage result) {
        return result != null && Boolean.FALSE.equals(result.success())
                && UNKNOWN.equals(json.readTree(result.content()).path(CODE).asString());
    }

    ToolResultPart execute(Scope scope,ToolInvocation call,String parent,List<ModelFileEdits.Change> changes) {
        Binding binding = scope.binding();
        git.checkBinding(binding);
        Entry pending = edits.pending(binding.id());
        Entry predecessor;
        boolean awaiting;
        try {
            // 优先核对所有旧候选；只有终态运行的发送观察期结束，才可用新请求比较。
            awaiting = observeComparisons(binding);
            predecessor = pending == null ? null : reconcile(binding, pending, scope);
        } catch (IllegalStateException unavailable) { return unknown(call,binding); }
        Entry existing = edits.existing(scope.runId(),scope.seq(),call.request().id());
        if (existing != null) return response(call,existing,binding);
        if (!active(scope.runId())) return call.failed("原运行已结束");
        String stamp = Instant.now().toString();
        String operation = Entry.operation(scope.runId(),scope.seq(),call.request().id());
        ModelFileEdits.Candidate candidate;
        // 获取远端当前头一次，随后所有原文和候选都使用同一不可变提交。
        try {
            String observed = git.head(binding.taskBranch());
            if (!parent.equals(observed)) return conflict(call, observed);
            var snapshot = new GitRepositoryFiles.Snapshot(git.objectsFor(binding.taskBranch(), parent), parent);
            candidate = ModelFileEdits.prepare(snapshot, changes, stamp, operation);
        } catch (ToolInputException | IllegalStateException failure) {
            // 此时还没有登记或发送任何写入，模型可以安全地重新读取并发起调用。
            return call.failed(failure.getMessage());
        }

        if (predecessor != null && !parent.equals(predecessor.parentSha())) return unknown(call, binding);
        if ((awaiting || predecessor != null) && candidate.sha().equals(parent)) return unknown(call, binding);
        Entry entry = new Entry(binding.id(),scope.runId(),scope.seq(),call.request().id(),parent,candidate.sha(),
                stamp,json.writeValueAsString(candidate.paths()),PENDING);
        boolean reserved = Boolean.TRUE.equals(transactions.execute(tx -> {
            if (!sessions.lockToolRun(scope.runId()).active()) throw new IllegalStateException("运行已结束");
            // 新候选和被比较的原调用在同一短事务登记，避免留下没有依据的最终结果。
            if (predecessor != null && edits.awaitComparison(predecessor) != 1) return false;
            if (edits.prepare(entry) == 1) return true;
            tx.setRollbackOnly();
            return false;
        }));
        if (!reserved) return unknown(call,binding);
        try {
            if (!parent.equals(candidate.sha())) {
                // 写入由远端 lease 原子比较父版本，免去有竞争窗口的额外网络读取。
                send(binding,entry);
            } else {
                observe(binding,entry);
            }
        } catch (IllegalStateException ambiguous) {
            // 远端可能已经接收；此处只核对，不立即重推。
            try {
                observe(binding,entry);
                observeComparisons(binding);
            } catch (IllegalStateException offline) { return unknown(call,binding); }
        }
        return response(call,edits.existing(entry.runId(),entry.assistantSeq(),entry.callId()),binding);
    }

    private boolean observeComparisons(Binding binding) {
        List<Entry> waiting = edits.comparisons(binding.id());
        if (waiting.isEmpty()) return false;
        String head = git.head(binding.taskBranch());
        boolean unresolved = false;
        for (Entry entry : waiting) {
            if (!observe(binding, entry, head)) unresolved = true;
        }
        return unresolved;
    }

    private Entry reconcile(Binding binding,Entry entry,Scope scope) {
        if (observe(binding,entry)) return null;
        if (!edits.running(entry.runId())) {
            finish(entry,NOT_SENT);
            if (edits.pending(binding.id()) == null) return null;
            if (!entry.runId().equals(scope.runId()) && edits.canCompare(entry)) return entry;
            throw new IllegalStateException("仍有远端推送待核对");
        }
        if (!entry.runId().equals(scope.runId()) || !active(entry.runId()))
            throw new IllegalStateException("原运行仍在处理写入");
        // 根据已持久化的原助手消息、父提交和时间戳恢复同一对象。
        List<ModelFileEdits.Change> changes = EditModelFilesTool.changes(json.readTree(edits.arguments(entry)));
        ModelFileEdits.Candidate recovered = ModelFileEdits.prepare(git.snapshot(binding,entry.parentSha()),changes,
                entry.stamp(),entry.operation());
        if (!recovered.sha().equals(entry.candidateSha())) throw new IllegalStateException("候选提交核对失败");
        send(binding,entry);
        return null;
    }

    private void send(Binding binding, Entry entry) {
        boolean admitted = Boolean.TRUE.equals(transactions.execute(tx ->
                sessions.lockToolRun(entry.runId()).active() && edits.startSend(entry) == 1));
        if (!admitted) throw new IllegalStateException("原运行或编辑已结束");
        // 收到传输错误时，远端仍可能接收推送。保留标记直至从分支历史确认结果。
        boolean uncertain = false;
        try {
            git.push(binding,entry.parentSha(),entry.candidateSha());
            finish(entry,PUSHED);
        } catch (IllegalStateException transport) {
            uncertain = true;
            edits.transportEnded(entry);
            throw transport;
        } finally {
            if (!uncertain) edits.endSend(entry);
        }
    }

    private boolean observe(Binding binding,Entry entry) {
        return observe(binding, entry, git.head(binding.taskBranch()));
    }

    private boolean observe(Binding binding, Entry entry, String head) {
        if (entry.candidateSha().equals(head)) {
            finish(entry,entry.parentSha().equals(head) ? UNCHANGED : PUSHED);
            return true;
        }
        if (entry.parentSha().equals(head)) return false;
        boolean delivered = head != null && !entry.parentSha().equals(entry.candidateSha()) &&
                ModelingGitRepository.contains(git.objectsFor(binding.taskBranch(),head),head,entry.candidateSha());
        finish(entry,delivered ? PUSHED : CONFLICT);
        return true;
    }

    private boolean active(String runId) {
        return Boolean.TRUE.equals(transactions.execute(tx -> sessions.lockToolRun(runId).active()));
    }

    private void finish(Entry entry,String state) {
        // 只有首次确认能更新展示指针和回执；迟到的完成不会覆盖后续编辑。
        transactions.executeWithoutResult(tx -> {
            SessionStore.ToolRunGuard guard = sessions.lockToolRun(entry.runId());
            if (edits.finish(entry.runId(),entry.assistantSeq(),entry.callId(),state) == 0) return;
            if (PUSHED.equals(state) || UNCHANGED.equals(state)) {
                edits.confirm(entry.sessionId(),entry.candidateSha());
                if (PUSHED.equals(state)) edits.closeSiblings(entry);
                if (guard.active()) {
                    SessionMessage.ToolCall original = new SessionMessage.ToolCall(entry.callId(),EditModelFilesTool.NAME,edits.arguments(entry));
                    SessionMessage previous = sessions.recordedToolResult(entry.runId(),entry.assistantSeq(),original);
                    SessionMessage confirmed = SessionMessage.result(success(original,entry,state));
                    if (previous == null) sessions.append(entry.runId(),confirmed);
                    else if (provisional(previous)) edits.resolveReceipt(entry.runId(),entry.assistantSeq(),entry.callId(),
                            json.writeValueAsString(confirmed));
                }
            }
        });
    }

    private ToolResultPart response(ToolInvocation call,Entry entry,Binding binding) {
        if (PENDING.equals(entry.state())) return unknown(call,binding);
        if (CONFLICT.equals(entry.state())) return conflict(call,git.head(binding.taskBranch()));
        if (NOT_SENT.equals(entry.state())) return call.failed("原调用结束，候选未送达");
        return success(call.request(),entry,entry.state());
    }

    private ToolResultPart success(SessionMessage.ToolCall call,Entry entry,String state) {
        return call.resultPart(json.writeValueAsString(Map.of(STATE,state,SHA,entry.candidateSha(),
                PATHS,json.readTree(entry.paths()))),true);
    }

    private ToolResultPart unknown(ToolInvocation call,Binding binding) {
        return call.failed(Map.of(CODE,UNKNOWN,LAST,binding.lastConfirmedSha()));
    }

    private ToolResultPart conflict(ToolInvocation call,String head) {
        return call.failed(Map.of(CODE,CONFLICT,HEAD,head==null ? "" : head));
    }
}
