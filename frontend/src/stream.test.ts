import { expect, it, vi } from 'vitest';
import { readAgentStream } from './stream';
import type { AgentEvent } from './types';

const progress = {
  type: 'PLAN_UPDATED', sessionId: 's', iteration: 6, text: null, tool: null, status: null,
  plan: { planId: 'p', originRunId: 'r1', version: 5, goal: '调整净销售额模型', status: 'WAITING_USER', waitingRunId: 'r2',
    todos: [{ id: '1', title: '核对', status: 'COMPLETED', note: '已确认' },
      { id: '2', title: '修改', status: 'IN_PROGRESS' }, { id: '3', title: '验证', status: 'PENDING' }] },
};
function response(event: object) {
  const end = { type: 'COMPLETED', sessionId: 's', iteration: 6, text: '审阅', tool: null, status: 'COMPLETED' };
  const bytes = new TextEncoder().encode('event: PLAN_UPDATED\ndata: ' + JSON.stringify(event)
    + '\n\nevent: COMPLETED\ndata: ' + JSON.stringify(end) + '\n\n');
  return new Response(new ReadableStream({ start(controller) {
    controller.enqueue(bytes.slice(0, 106));
    controller.enqueue(bytes.slice(106));
    controller.close();
  } }), { headers: { 'content-type': 'text/event-stream' } });
}
it('reads a nonterminal plan event', async () => {
  const events: AgentEvent[] = [];
  await readAgentStream(response(progress), 's', e => events.push(e));
  expect(events.map(e => e.type)).toEqual(['PLAN_UPDATED', 'COMPLETED']);
  expect(events[0].plan).toEqual(progress.plan);
});
it('rejects invalid progress', async () => {
  for (const invalid of [{ plan: undefined }, { sessionId: 'other' },
    ...[{ version: 0 }, { waitingRunId: null }, { status: 'UNKNOWN' }, { todos: [{}] }].map(change =>
      ({ plan: { ...progress.plan, ...change } }))]) {
    await expect(readAgentStream(response({ ...progress, ...invalid }), 's', vi.fn())).rejects.toThrow();
  }
});

it('reads reasoning delta events', async () => {
  const reasoning = { type: 'REASONING_DELTA', sessionId: 's', iteration: 1, text: '先思考', tool: null, status: null };
  const end = { type: 'COMPLETED', sessionId: 's', iteration: 1, text: '回答', tool: null, status: 'COMPLETED' };
  const body = 'event: REASONING_DELTA\ndata: ' + JSON.stringify(reasoning)
    + '\n\nevent: COMPLETED\ndata: ' + JSON.stringify(end) + '\n\n';
  const events: AgentEvent[] = [];
  await readAgentStream(new Response(body, { headers: { 'content-type': 'text/event-stream' } }), 's', e => events.push(e));
  expect(events.map(e => e.type)).toEqual(['REASONING_DELTA', 'COMPLETED']);
  expect(events[0].text).toBe('先思考');
});
