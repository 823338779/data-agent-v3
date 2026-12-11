package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.tool.ToolCallLifecycleListener;
import com.dataagent.model.tool.ToolCallOutcome;
import com.dataagent.model.tool.ToolInvocation;
import java.util.List;

final class RecordingToolCallLifecycleListener implements ToolCallLifecycleListener {
    private final List<String> lifecycleEvents;
    private final List<ToolCallOutcome> outcomes;

    RecordingToolCallLifecycleListener(List<String> lifecycleEvents, List<ToolCallOutcome> outcomes) {
        this.lifecycleEvents = lifecycleEvents;
        this.outcomes = outcomes;
    }

    @Override
    public void beforeToolCall(ToolInvocation invocation) {
        lifecycleEvents.add("before:" + invocation.toolCall().id());
    }

    @Override
    public void afterToolCall(ToolCallOutcome outcome) {
        outcomes.add(outcome);
        lifecycleEvents.add("after:" + outcome.invocation().toolCall().id() + ":" + outcome.completionStatus());
    }
}
