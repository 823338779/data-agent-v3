import { describe, expect, it } from 'vitest';
import { applyAgentEvent } from './conversation';
import type { AssistantMessage } from './types';

describe('applyAgentEvent', () => {
  it('marks paused startWorkFlow tool card as pending across iterations on COMPLETED', () => {
    const initial: AssistantMessage = {
      id: 'm1',
      role: 'assistant',
      parts: [],
      state: 'streaming',
      phase: 'starting',
      note: null,
    };

    const started = applyAgentEvent(initial, {
      type: 'TOOL_STARTED',
      sessionId: 's1',
      iteration: 1,
      text: null,
      tool: {
        id: 'call_wf_1',
        name: 'startWorkFlow',
        arguments: '{"workflow":"dbt-modeling","request":"改模型"}',
        result: null,
        error: false,
        durationMs: null,
      },
      status: null,
    });

    const completed = applyAgentEvent(started, {
      type: 'COMPLETED',
      sessionId: 's1',
      iteration: 3,
      text: '请审阅',
      tool: null,
      status: 'COMPLETED',
      pendingToolCallId: 'call_wf_1',
      pendingQuestion: {
        toolCallId: 'inner_q_1',
        question: '请审阅',
        options: [],
        kind: 'review',
        actions: ['commit'],
      },
    });

    const toolPart = completed.parts.find(part => part.kind === 'tool');
    expect(toolPart?.kind === 'tool' ? toolPart.state : null).toBe('pending');
  });
});
