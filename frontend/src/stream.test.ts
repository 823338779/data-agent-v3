import { expect, it } from 'vitest';
import { readAgentStream } from './stream';
import type { AgentEvent } from './types';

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
