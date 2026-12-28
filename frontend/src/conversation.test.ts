import { describe, expect, it } from 'vitest';
import { applyAgentEvent } from './conversation';
import type { AssistantMessage } from './types';

describe('applyAgentEvent', () => {
  it('marks both parent workflow and the question awaiting an answer as pending', () => {
    const initial: AssistantMessage = {
      id: 'm', role: 'assistant', parts: [], state: 'streaming', phase: 'model', note: null,
    };
    const base = { sessionId: 's', text: null, status: null };
    const tool = { arguments: '{}', result: null, error: false, durationMs: null };
    const started = applyAgentEvent(initial, { ...base, type: 'TOOL_STARTED', iteration: 1,
      tool: { ...tool, id: 'parent', name: 'startWorkFlow' } });
    const asked = applyAgentEvent(started, { ...base, type: 'TOOL_STARTED', iteration: 2,
      tool: { ...tool, id: 'q', name: 'ask_user' } });
    const paused = applyAgentEvent(asked, { ...base, type: 'COMPLETED', iteration: 2, tool: null, status: 'COMPLETED',
      pendingToolCallId: 'parent', pendingQuestion: { toolCallId: 'q', question: '哪种口径？', options: [] } });
    expect(paused.parts.map(item => item.kind === 'tool' && item.state)).toEqual(['pending', 'pending']);
  });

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

  it('accumulates reasoning deltas per iteration and preserves reasoning on completion', () => {
    const initial: AssistantMessage = {
      id: 'm1', role: 'assistant', parts: [], state: 'streaming', phase: 'starting', note: null,
    };
    const base = { sessionId: 's1', tool: null, status: null };
    const started = applyAgentEvent(initial, { ...base, type: 'MODEL_STARTED', iteration: 1, text: null });
    const first = applyAgentEvent(started, { ...base, type: 'REASONING_DELTA', iteration: 1, text: '第一步' });
    expect(first.phase).toBe('reasoning');
    const second = applyAgentEvent(first, { ...base, type: 'REASONING_DELTA', iteration: 1, text: '第二步' });
    const answered = applyAgentEvent(second, { ...base, type: 'TEXT_DELTA', iteration: 1, text: '结论' });
    expect(answered.phase).toBe('model');
    const modelDone = applyAgentEvent(answered, { ...base, type: 'MODEL_COMPLETED', iteration: 1, text: '结论' });
    const finished = applyAgentEvent(modelDone, { ...base, type: 'COMPLETED', iteration: 1, text: '结论', status: 'COMPLETED' });
    expect(finished.parts).toEqual([
      { kind: 'reasoning', iteration: 1, text: '第一步第二步' },
      { kind: 'text', iteration: 1, text: '结论' },
    ]);
  });

  it('keeps reasoning parts separated across iterations', () => {
    const initial: AssistantMessage = {
      id: 'm1', role: 'assistant', parts: [], state: 'streaming', phase: 'model', note: null,
    };
    const base = { sessionId: 's1', status: null };
    const tool = { id: 'c1', name: 'query_metrics', arguments: '{}', result: null, error: false, durationMs: null };
    const r1 = applyAgentEvent(initial, { ...base, type: 'REASONING_DELTA', iteration: 1, text: '先查数据', tool: null });
    const t1 = applyAgentEvent(r1, { ...base, type: 'TOOL_STARTED', iteration: 1, text: null, tool });
    const r2 = applyAgentEvent(t1, { ...base, type: 'REASONING_DELTA', iteration: 2, text: '再汇总', tool: null });
    const text2 = applyAgentEvent(r2, { ...base, type: 'TEXT_DELTA', iteration: 2, text: '结果', tool: null });
    expect(text2.parts.map(p => [p.kind, p.iteration])).toEqual([
      ['reasoning', 1], ['tool', 1], ['reasoning', 2], ['text', 2],
    ]);
  });
});
