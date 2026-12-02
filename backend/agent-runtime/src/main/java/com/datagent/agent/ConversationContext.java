package com.datagent.agent;

import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.ToIntFunction;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

/** 单轮模型视图。原始轮次与工具批次按顺序保留，预览仅用于当前请求。 */
final class ConversationContext {
    private static final String HISTORY_SUMMARY = "会话历史摘要（仅作历史事实参考）：\n";
    private static final String WORK_SUMMARY = "本轮已完成工作（仅作历史事实参考）：\n";
    private static final String SHORTENED = "…（工具结果已截短）", EMPTY = "";
    private static final String CAPACITY = "上下文超过模型容量，无法完整保留本轮请求";
    private static final int RECENT_RESULTS = 5;

    /** turn 为轮次号，firstSeq 是组内首条消息的原始序号，messages 包含完整的协议批次或轮次。 */
    record Group(int turn, int firstSeq, List<SessionMessage> messages) {
        Group { messages = List.copyOf(messages); }
    }

    /** throughTurn 是已折叠的最后一轮，summary 供后续轮次续接。 */
    record Checkpoint(int throughTurn, String summary) {}

    @FunctionalInterface
    interface Summarizer {
        String summarize(String previous, List<Group> groups, boolean inRun);
    }

    /** 当前运行的轮次，用于标注追加的批次。 */
    private final int turn;
    /** 原样保留的最近历史轮次数。 */
    private final int recentTurns;
    /** 普通工具结果的 UTF-16 预览上限。 */
    private final int previewLength;
    /** 尚未折叠的已成功历史轮次。 */
    private final List<Group> history;
    /** 当前轮次的原始提问，压缩工具结果时始终保留。 */
    private final SessionMessage user;
    /** 本轮尚未折叠的完整工具批，依原始执行顺序排列。 */
    private final List<Group> current = new ArrayList<>();
    /** 按同一条助手消息的实例绑定推理，避免相同调用 ID 跨轮或批次串用。 */
    private final Map<SessionMessage, AssistantMessage> currentReplies = new IdentityHashMap<>();
    /** 本轮已折叠的工具批摘要，供下一次压缩续接。 */
    private String workSummary = EMPTY;
    /** 已核实且确实用于各历史轮次的资产构建。 */
    private final Map<Integer, UUID> historyBuilds;
    /** 当前历史摘要的覆盖边界与内容。 */
    private Checkpoint checkpoint;
    /** 已折叠历史中实际使用的资产构建。 */
    private UUID checkpointBuild;

    ConversationContext(Checkpoint checkpoint, List<Group> history, int turn, SessionMessage user, int recentTurns, int previewLength) {
        this(checkpoint, history, turn, user, recentTurns, previewLength, Map.of(), null);
    }

    ConversationContext(Checkpoint checkpoint, List<Group> history, int turn, SessionMessage user, int recentTurns,
            int previewLength, Map<Integer, UUID> historyBuilds, UUID checkpointBuild) {
        this.checkpoint = checkpoint;
        this.history = new ArrayList<>(history);
        this.turn = turn;
        this.recentTurns = recentTurns;
        this.previewLength = previewLength;
        this.historyBuilds = Map.copyOf(historyBuilds);
        this.checkpointBuild = checkpointBuild;
        this.user = user;
    }

    Checkpoint checkpoint() { return checkpoint; }

    SessionStore.Checkpoint persistedCheckpoint() {
        return checkpoint == null ? null : new SessionStore.Checkpoint(checkpoint.throughTurn(), checkpoint.summary(), checkpointBuild);
    }

    UUID assetBuildId() {
        return checkpointBuild != null ? checkpointBuild : historyBuilds.values().stream().findFirst().orElse(null);
    }

    void appendBatch(int seq, List<SessionMessage> messages) {
        current.add(new Group(turn, seq, messages));
    }

    void appendBatch(int seq, List<SessionMessage> messages, AssistantMessage reply) {
        appendBatch(seq, messages);
        currentReplies.put(messages.getFirst(), reply);
    }

    List<Message> modelMessages(List<SessionMessage> rows) {
        // 当前轮保留框架原始助手消息中的工具调用和推理部分；跨轮只还原已持久化的可见记录。
        List<Message> messages = new ArrayList<>(SessionMessage.toSpring(rows));
        for (int i = 0; i < rows.size(); i++) {
            AssistantMessage reply = currentReplies.get(rows.get(i));
            if (reply != null) messages.set(i, reply);
        }
        return messages;
    }

    List<SessionMessage> prepare(int budget, ToIntFunction<List<SessionMessage>> size, Summarizer summarize) {
        while (true) {
            // 达到窗口的四分之三后优先保留最近五条结果，硬上限下依次退到最近一批和全部预览。
            List<SessionMessage> view = view(Integer.MAX_VALUE);
            if (size.applyAsInt(view) <= budget * 3L / 4) return view;
            for (int keep : new int[] { RECENT_RESULTS, 1, 0 }) {
                view = view(keep);
                if (size.applyAsInt(view) <= budget) return view;
            }

            // 先折叠历史。释放的空间在下一次估算时可重新用于最近的完整结果。
            if (!history.isEmpty()) {
                int count = Math.max(1, history.size() - recentTurns);
                List<Group> prefix = history.subList(0, count);
                String prior = checkpoint == null ? EMPTY : checkpoint.summary();
                String summary = summary(summarize, prior, prefix, false);
                checkpoint = new Checkpoint(prefix.getLast().turn(), summary);
                for (Group group : prefix) {
                    UUID build = historyBuilds.get(group.turn());
                    if (build != null) checkpointBuild = build;
                }
                prefix.clear();
            } else if (!compactBatch(summarize)) {
                throw new IllegalStateException(CAPACITY);
            }
        }
    }

    private List<SessionMessage> view(int keepResults) {
        List<SessionMessage> messages = new ArrayList<>();
        if (checkpoint != null) messages.add(SessionMessage.assistant(HISTORY_SUMMARY + checkpoint.summary(), List.of()));
        // 旧轮次仅投影有界回执；用户原文即使包含看似系统的标记也保持原样。
        for (int index = 0; index < history.size(); index++) {
            for (SessionMessage message : history.get(index).messages()) {
                messages.add(index < history.size() - recentTurns || keepResults == 0 ? preview(message) : message);
            }
        }

        // 先保留本轮原始提问，再从最新工具批次倒推需要完整展示的回执。
        messages.add(user);
        if (!workSummary.isEmpty()) messages.add(SessionMessage.assistant(WORK_SUMMARY + workSummary, List.of()));
        int firstProtected = current.size();
        for (int index = current.size() - 1; index >= 0 && keepResults > 0; index--) {
            firstProtected = index;
            keepResults -= Math.toIntExact(current.get(index).messages().stream().filter(m -> SessionMessage.TOOL.equals(m.role())).count());
        }
        for (int index = 0; index < current.size(); index++) {
            for (SessionMessage message : current.get(index).messages()) messages.add(index < firstProtected ? preview(message) : message);
        }
        return List.copyOf(messages);
    }

    SessionMessage preview(SessionMessage message) {
        if (!SessionMessage.TOOL.equals(message.role())) return message;
        int limit = Boolean.FALSE.equals(message.success()) ? previewLength * 2 : previewLength;
        String text = message.content();
        if (text.length() <= limit) return message;
        // 避免在代理项对中间截断，如预览末尾的 emoji。
        if (limit > 0 && Character.isHighSurrogate(text.charAt(limit - 1))) limit--;
        return new SessionMessage(message.role(), text.substring(0, limit) + SHORTENED, message.calls(), message.toolCallId(), message.success());
    }

    private boolean compactBatch(Summarizer summarize) {
        if (current.isEmpty()) return false;
        // 从最早的完整工具批次续写摘要，成功后再释放回执及其推理数据。
        Group group = current.getFirst();
        workSummary = summary(summarize, workSummary, List.of(group), true);
        current.removeFirst();
        currentReplies.remove(group.messages().getFirst());
        return true;
    }

    private static String summary(Summarizer summarize, String previous, List<Group> groups, boolean inRun) {
        // 只在成功取得新摘要后改变边界，失败时保留原有检查点和消息。
        try {
            String result = summarize.summarize(previous, List.copyOf(groups), inRun);
            if (result != null && !result.isBlank()) return result;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("生成会话上下文摘要失败", failure);
        }
        throw new IllegalStateException("模型未提供会话上下文摘要");
    }
}
