import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { apiFetch, apiJson } from './api';
import App from './App';
import type { Conversation } from './types';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
}));

const headers = { 'Content-Type': 'text/event-stream' };
let snapshot: Conversation;

function sseLine(event: Record<string, unknown>) {
  return 'event: ' + event.type + '\ndata: ' + JSON.stringify({
    sessionId: 's', iteration: 1, status: null, tool: null, text: null, ...event,
  }) + '\n\n';
}

beforeEach(() => {
  window.history.replaceState(null, '', '/chat/s');
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  snapshot = { id: 's', title: '历史', messages: [] };
  vi.mocked(apiJson).mockImplementation(async path => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return [{ sessionId: 's', title: '历史' }];
    return snapshot;
  });
});

afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

async function open() {
  render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />);
  await screen.findAllByText('历史');
}

async function send() {
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '分析数据' } });
  const button = screen.getByRole('button', { name: '发送消息' });
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
}

it('expands reasoning while streaming and auto-collapses when text arrives and completes', async () => {
  let streamController!: ReadableStreamDefaultController<Uint8Array>;
  const encoder = new TextEncoder();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      streamController = controller;
      controller.enqueue(encoder.encode(sseLine({ type: 'MODEL_STARTED' })));
      controller.enqueue(encoder.encode(sseLine({ type: 'REASONING_DELTA', text: '正在分析数据' })));
    },
  });
  vi.mocked(apiFetch).mockResolvedValue(new Response(body, { headers }));
  await open();
  await send();

  const reasoningText = await screen.findByText('正在分析数据');
  const details = reasoningText.closest('details') as HTMLDetailsElement;
  expect(details).not.toBeNull();
  expect(details.open).toBe(true);
  expect(details.querySelector('summary')?.textContent).toContain('正在思考');

  streamController.enqueue(encoder.encode(sseLine({ type: 'TEXT_DELTA', text: '最终答案' })));
  streamController.enqueue(encoder.encode(sseLine({ type: 'COMPLETED', text: '最终答案', status: 'COMPLETED' })));
  streamController.close();

  await screen.findByText('最终答案');
  await waitFor(() => expect(details.open).toBe(false));
  expect(details.querySelector('summary')?.textContent).toContain('思考过程');
});

it('respects manual toggle during streaming', async () => {
  let streamController!: ReadableStreamDefaultController<Uint8Array>;
  const encoder = new TextEncoder();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      streamController = controller;
      controller.enqueue(encoder.encode(sseLine({ type: 'MODEL_STARTED' })));
      controller.enqueue(encoder.encode(sseLine({ type: 'REASONING_DELTA', text: '第一段思考' })));
    },
  });
  vi.mocked(apiFetch).mockResolvedValue(new Response(body, { headers }));
  await open();
  await send();

  const reasoningText = await screen.findByText('第一段思考');
  const details = reasoningText.closest('details') as HTMLDetailsElement;
  expect(details.open).toBe(true);

  fireEvent.click(details.querySelector('summary')!);
  await waitFor(() => expect(details.open).toBe(false));

  streamController.enqueue(encoder.encode(sseLine({ type: 'REASONING_DELTA', text: '第二段思考' })));
  await screen.findByText('第一段思考第二段思考');
  expect(details.open).toBe(false);

  streamController.enqueue(encoder.encode(sseLine({ type: 'COMPLETED', text: '完成', status: 'COMPLETED' })));
  streamController.close();
  await screen.findByText('完成');
});

it('renders history reasoning collapsed by default and copies only final text', async () => {
  const writeText = vi.fn().mockResolvedValue(undefined);
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
  snapshot = {
    id: 's',
    title: '历史',
    messages: [
      { id: 'r1:user', role: 'user', content: '查指标' },
      {
        id: 'r1:assistant',
        role: 'assistant',
        state: 'completed',
        phase: 'model',
        note: null,
        parts: [
          { kind: 'reasoning', iteration: 1, text: '历史思考' },
          { kind: 'text', iteration: 1, text: '历史结论' },
        ],
      },
    ],
  };

  await open();
  await screen.findByText('历史结论');
  const details = screen.getByText('历史思考').closest('details') as HTMLDetailsElement;
  expect(details).not.toBeNull();
  expect(details.open).toBe(false);

  fireEvent.click(details.querySelector('summary')!);
  await waitFor(() => expect(details.open).toBe(true));

  fireEvent.click(screen.getByRole('button', { name: '复制回复' }));
  await waitFor(() => expect(writeText).toHaveBeenCalledWith('历史结论'));
});

it('groups consecutive reasoning and tool steps inside an outer collapsible trace group', async () => {
  snapshot = {
    id: 's',
    title: '历史',
    messages: [
      { id: 'r1:user', role: 'user', content: '查指标' },
      {
        id: 'r1:assistant',
        role: 'assistant',
        state: 'completed',
        phase: 'model',
        note: null,
        parts: [
          { kind: 'reasoning', iteration: 1, text: '先查知识库' },
          {
            kind: 'tool',
            iteration: 1,
            state: 'success',
            tool: { id: 't1', name: 'search_knowledge', arguments: '{}', result: '{"ok":true}', error: false, durationMs: 42 },
          },
          { kind: 'text', iteration: 2, text: '最终结论' },
        ],
      },
    ],
  };

  await open();
  await screen.findByText('最终结论');
  const groupSummary = screen.getByText('执行过程 · 1 步思考、1 次工具调用');
  const outerDetails = groupSummary.closest('details') as HTMLDetailsElement;
  expect(outerDetails).not.toBeNull();
  expect(outerDetails.open).toBe(false);

  fireEvent.click(groupSummary);
  await waitFor(() => expect(outerDetails.open).toBe(true));
  expect(screen.getByText('检索知识库')).toBeTruthy();
  expect(screen.getByText('先查知识库')).toBeTruthy();
});
