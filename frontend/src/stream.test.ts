import { describe, expect, it } from 'vitest';
import { readAgentStream } from './stream';
import type { AgentEvent } from './types';

const baseEvent: AgentEvent = {
  type: 'TEXT_DELTA', sessionId: 'session-1', iteration: 1,
  text: '你好', tool: null, status: null,
};

function responseFor(chunks: Uint8Array[], status = 200) {
  return new Response(new ReadableStream({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk);
      controller.close();
    },
  }), { status, headers: { 'content-type': 'text/event-stream; charset=utf-8' } });
}

function frame(event: AgentEvent) {
  return `event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`;
}

const encoder = new TextEncoder();
const completed: AgentEvent = { ...baseEvent, type: 'COMPLETED', text: '你好', status: 'COMPLETED' };

describe('readAgentStream', () => {
  it('decodes UTF-8 split inside a character and CRLF split between chunks', async () => {
    const wire = encoder.encode((frame(baseEvent) + frame(completed)).replaceAll('\n', '\r\n'));
    const chunks = Array.from(wire, (_, index) => wire.slice(index, index + 1));
    const received: AgentEvent[] = [];
    await readAgentStream(responseFor(chunks), 'session-1', event => received.push(event));
    expect(received.map(event => event.text)).toEqual(['你好', '你好']);
  });

  it('joins multiline data and ignores SSE comments and unknown fields', async () => {
    const wire = `: heartbeat\nretry: 1000\nevent: TEXT_DELTA\ndata: {"type":"TEXT_DELTA","sessionId":"session-1",\ndata: "iteration":1,"text":"你好","tool":null,"status":null}\n\n${frame(completed)}`;
    const received: AgentEvent[] = [];
    await readAgentStream(responseFor([encoder.encode(wire)]), 'session-1', event => received.push(event));
    expect(received[0]).toEqual(baseEvent);
    expect(received).toHaveLength(2);
  });

  it('keeps delivered text but reports a connection that ends without a terminal event', async () => {
    const received: AgentEvent[] = [];
    await expect(readAgentStream(responseFor([encoder.encode(frame(baseEvent))]), 'session-1', event => received.push(event)))
      .rejects.toThrow(/中断/);
    expect(received).toEqual([baseEvent]);
  });

  it('surfaces an HTTP API error before attempting to parse SSE', async () => {
    const response = new Response(JSON.stringify({ code: 'MODEL_NOT_CONFIGURED', message: '请配置 AI_API_KEY 和 AI_MODEL' }), {
      status: 503, headers: { 'content-type': 'application/json' },
    });
    await expect(readAgentStream(response, 'session-1', () => {})).rejects.toThrow('请配置 AI_API_KEY 和 AI_MODEL');
  });

  it('delivers a terminal ERROR as an event without reporting a second disconnect', async () => {
    const error: AgentEvent = { ...baseEvent, type: 'ERROR', text: '模型请求失败，请重试。', status: 'FAILED' };
    const received: AgentEvent[] = [];
    await readAgentStream(responseFor([encoder.encode(frame(error))]), 'session-1', event => received.push(event));
    expect(received).toEqual([error]);
  });

  it('rejects an event for another conversation before displaying it', async () => {
    const received: AgentEvent[] = [];
    await expect(readAgentStream(responseFor([encoder.encode(frame({ ...completed, sessionId: 'other-session' }))]), 'session-1', event => received.push(event)))
      .rejects.toThrow(/会话/);
    expect(received).toEqual([]);
  });

  it('reports malformed JSON as a response error', async () => {
    await expect(readAgentStream(responseFor([encoder.encode('event: TEXT_DELTA\ndata: {broken}\n\n')]), 'session-1', () => {}))
      .rejects.toThrow(/响应/);
  });

  it('aborts a pending read and cancels the body without waiting for more bytes', async () => {
    let cancelled = false;
    const response = new Response(new ReadableStream({ cancel() { cancelled = true; } }), {
      headers: { 'content-type': 'text/event-stream' },
    });
    const controller = new AbortController();
    const reading = readAgentStream(response, 'session-1', () => {}, controller.signal);
    controller.abort();
    await expect(reading).rejects.toMatchObject({ name: 'AbortError' });
    expect(cancelled).toBe(true);
  });
});
