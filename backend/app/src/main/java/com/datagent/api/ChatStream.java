package com.datagent.api;

import com.datagent.agent.AgentRunner;
import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import java.util.function.Consumer;

/** 将一次业务运行的回调写成聊天页约定的 SSE 帧。 */
public final class ChatStream implements AgentRunner.Listener {
    /**
     * @param type 聊天页监听的 SSE 事件名
     * @param runId 当前业务运行标识
     * @param seq 本次运行递增的帧序号，也是 SSE 的 id
     * @param messageSeq 本帧对应的消息位置，同批工具共用助手消息位置
     * @param text 正文增量、已提交的答复或失败原因
     * @param call 当前工具调用
     * @param result 工具执行回执
     */
    public record Frame(String type, String runId, long seq, int messageSeq, String text, SessionMessage.ToolCall call, SessionMessage result) {
        public static final String STARTED = "run.started", DELTA = "text.delta", COMPLETED = "run.completed";
        public static final String FAILED = "run.failed";
        public static final String TOOL_STARTED = "tool.started", TOOL_FINISHED = "tool.finished";

        boolean terminal() {
            return COMPLETED.equals(type) || FAILED.equals(type);
        }
    }

    /** SSE 帧归属的业务运行。 */
    private final String runId;
    /** 接收当前连接的帧。 */
    private final Consumer<Frame> output;
    /** 当前连接已经分配的最后一个帧序号。 */
    private long sequence;

    private ChatStream(String runId, Consumer<Frame> output) {
        this.runId = runId;
        this.output = output;
    }

    public static void write(AgentRunner runner, SessionStore.GraphRun run, Consumer<Frame> output) {
        // 每次运行独立编号，即使首次数据库操作失败，也能标识失败帧的归属。
        runner.execute(run, new ChatStream(run.runId(), output));
    }

    @Override
    public void started() {
        send(Frame.STARTED, 0, null, null, null);
    }

    @Override
    public void textDelta(int position, String text) {
        send(Frame.DELTA, position, text, null, null);
    }

    @Override
    public void toolStarted(int position, SessionMessage.ToolCall call) {
        send(Frame.TOOL_STARTED, position, null, call, null);
    }

    @Override
    public void toolFinished(int position, SessionMessage.ToolCall call, SessionMessage result) {
        send(Frame.TOOL_FINISHED, position, null, call, result);
    }

    @Override
    public void completed(int position, String text) {
        send(Frame.COMPLETED, position, text, null, null);
    }

    @Override
    public void failed(int position, String reason) {
        send(Frame.FAILED, position, reason, null, null);
    }

    private synchronized void send(String type, int position, String text, SessionMessage.ToolCall call, SessionMessage result) {
        // 编号与入队顺序一致，模型增量和业务回调可以在不同线程上交付。
        output.accept(new Frame(type, runId, ++sequence, position, text, call, result));
    }
}
