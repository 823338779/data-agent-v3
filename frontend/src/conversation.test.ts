import { describe, expect, it } from 'vitest';
import { applyAgentEvent, finishResponse, updateResponse } from './conversation';
import type { AgentEvent, AgentToolCall, AssistantMessage, Conversation } from './types';

const initial: AssistantMessage = {
  id: 'answer-1', role: 'assistant', parts: [], state: 'streaming', phase: 'starting', note: null,
};
const base: AgentEvent = {
  type: 'STARTED', sessionId: 'session-1', iteration: 0, text: null, tool: null, status: null,
};
const tool: AgentToolCall = {
  id: 'call-1', name: 'calculate', arguments: '{"operation":"ADD","left":1,"right":2}',
  result: null, error: false, durationMs: null,
};

describe('assistant response state', () => {
  it('corrects each model round independently without duplicating the final answer', () => {
    let message = applyAgentEvent(initial, { ...base, type: 'TEXT_DELTA', iteration: 1, text: '先计算' });
    message = applyAgentEvent(message, { ...base, type: 'MODEL_COMPLETED', iteration: 1, text: '先进行计算。' });
    message = applyAgentEvent(message, { ...base, type: 'TEXT_DELTA', iteration: 2, text: '结果' });
    message = applyAgentEvent(message, { ...base, type: 'COMPLETED', iteration: 2, text: '结果为 3。', status: 'COMPLETED' });
    expect(message.parts).toEqual([
      { kind: 'text', iteration: 1, text: '先进行计算。' },
      { kind: 'text', iteration: 2, text: '结果为 3。' },
    ]);
    expect(message.state).toBe('completed');
  });

  it('places live tool arguments inline and replaces them with the real error result', () => {
    let message = applyAgentEvent(initial, { ...base, type: 'TOOL_STARTED', iteration: 1, tool });
    expect(message.parts).toEqual([{ kind: 'tool', iteration: 1, tool, state: 'running' }]);
    message = applyAgentEvent(message, {
      ...base, type: 'TOOL_COMPLETED', iteration: 1,
      tool: { ...tool, result: '除数不能为零', error: true, durationMs: 14 },
    });
    expect(message.parts).toEqual([{
      kind: 'tool', iteration: 1, tool: { ...tool, result: '除数不能为零', error: true, durationMs: 14 }, state: 'error',
    }]);
  });

  it('finishes a successful tool call with its measured duration', () => {
    const message = applyAgentEvent(initial, {
      ...base, type: 'TOOL_COMPLETED', iteration: 1, tool: { ...tool, result: '3', durationMs: 2 },
    });
    expect(message.parts).toEqual([{
      kind: 'tool', iteration: 1, tool: { ...tool, result: '3', durationMs: 2 }, state: 'success',
    }]);
  });

  it('preserves both tool calls when two model rounds reuse the same call id', () => {
    const firstTool = { ...tool, id: 'call_0' };
    const secondTool = { ...firstTool, arguments: '{"operation":"ADD","left":3,"right":4}' };
    let message = applyAgentEvent(initial, { ...base, type: 'TOOL_STARTED', iteration: 1, tool: firstTool });
    message = applyAgentEvent(message, {
      ...base, type: 'TOOL_COMPLETED', iteration: 1, tool: { ...firstTool, result: '3', durationMs: 2 },
    });
    message = applyAgentEvent(message, { ...base, type: 'TOOL_STARTED', iteration: 2, tool: secondTool });
    message = applyAgentEvent(message, {
      ...base, type: 'TOOL_COMPLETED', iteration: 2, tool: { ...secondTool, result: '7', durationMs: 3 },
    });
    expect(message.parts).toHaveLength(2);
    expect(message.parts).toEqual([
      { kind: 'tool', iteration: 1, tool: { ...firstTool, result: '3', durationMs: 2 }, state: 'success' },
      { kind: 'tool', iteration: 2, tool: { ...secondTool, result: '7', durationMs: 3 }, state: 'success' },
    ]);
  });

  it('preserves partial text and marks unconfirmed tool results unknown on error', () => {
    let message = applyAgentEvent(initial, { ...base, type: 'TEXT_DELTA', iteration: 1, text: '已有内容' });
    message = applyAgentEvent(message, { ...base, type: 'TOOL_STARTED', iteration: 1, tool });
    message = applyAgentEvent(message, { ...base, type: 'ERROR', text: '模型请求失败', status: 'FAILED' });
    expect(message.state).toBe('failed');
    expect(message.note).toBe('模型请求失败');
    expect(message.parts[0]).toEqual({ kind: 'text', iteration: 1, text: '已有内容' });
    expect(message.parts[1]).toMatchObject({ kind: 'tool', state: 'unknown' });
  });

  it.each(['stopped', 'failed'] as const)('keeps confirmed tool results when the stream is %s', state => {
    let message = applyAgentEvent(initial, { ...base, type: 'TOOL_COMPLETED', iteration: 1,
      tool: { ...tool, result: '3', durationMs: 2 } });
    message = applyAgentEvent(message, { ...base, type: 'TOOL_STARTED', iteration: 2, tool });
    const ended = finishResponse(message, state, '流已结束');
    expect(ended.state).toBe(state);
    expect(ended.parts).toMatchObject([{ state: 'success', tool: { result: '3' } }, { state: 'unknown' }]);
  });

  it('shows an iteration limit without inventing an answer', () => {
    const message = applyAgentEvent(initial, { ...base, type: 'COMPLETED', status: 'ITERATION_LIMIT' });
    expect(message.state).toBe('limit');
    expect(message.parts).toEqual([]);
    expect(message.note).toMatch(/轮次/);
  });

  it('ignores delayed events once a response has been stopped', () => {
    const stopped = { ...initial, state: 'stopped' as const };
    expect(applyAgentEvent(stopped, { ...base, type: 'TEXT_DELTA', iteration: 1, text: '延迟内容' })).toBe(stopped);
  });

  it('updates the originating conversation even after the selected conversation changes', () => {
    const conversations: Conversation[] = [
      { id: 'session-1', title: 'first', messages: [initial] },
      { id: 'session-2', title: 'second', messages: [{ ...initial, id: 'answer-2' }] },
    ];
    const next = updateResponse(conversations, 'session-1', 'answer-1', message => ({ ...message, note: 'first only' }));
    expect(next[0].messages[0]).toMatchObject({ note: 'first only' });
    expect(next[1]).toBe(conversations[1]);
  });
});
