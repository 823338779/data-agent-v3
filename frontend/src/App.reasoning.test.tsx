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

it('updates a live context compression notice in place before the next model answer', async () => {
  const compression = { status: 'RUNNING', messageCount: 9, tokensBefore: 8200, tokensAfter: null, durationMs: null, visitId: null };
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start(stream) { controller = stream; } });
  const push = (event: Record<string, unknown>) => controller.enqueue(new TextEncoder().encode(sseLine(event)));
  vi.mocked(apiFetch).mockResolvedValue(new Response(body, { headers }));
  await open();
  await send();
  push({ type: 'CONTEXT_COMPRESSION', compression });
  const active = await screen.findByText('正在压缩上下文');
  expect(active.closest('details')).toBeNull();
  expect(screen.queryByText('正在连接模型')).toBeNull();
  push({ type: 'CONTEXT_COMPRESSION', compression: { ...compression, status: 'COMPLETED', tokensAfter: 1700, durationMs: 526 } });
  push({ type: 'MODEL_STARTED' });
  push({ type: 'COMPLETED', status: 'COMPLETED', text: '本轮结论' });
  controller.close();
  await screen.findByText('本轮结论');
  expect(screen.queryByText('正在压缩上下文')).toBeNull();
  const notice = screen.getByRole('status', { name: '上下文压缩' });
  expect(notice.textContent).toContain('已压缩上下文');
  expect(notice.textContent).toContain('9 条消息');
  expect(notice.textContent).toContain('8,200 → 1,700');
  expect(notice.textContent).toContain('526 ms');
});

it('restores compression attempts in order inside the workflow without counting them as tools', async () => {
  const node = { instanceId: 'w', workflowName: 'dbt-modeling', nodeId: 'spec', visitId: 'v', status: 'COMPLETED', output: '需求确认' } as const;
  const tool = { id: 'a', name: 'git_read', arguments: '{}', result: '完成', durationMs: 12, error: false, visitId: 'v' };
  const compression = { visitId: 'v', messageCount: 4, tokensBefore: 6200, durationMs: 38 };
  snapshot.messages = [{ id: 'r1', role: 'assistant', phase: 'model', state: 'completed', note: null, parts: [
    { kind: 'workflow', iteration: 0, node },
    { kind: 'tool', iteration: 1, state: 'success', tool },
    { kind: 'compression', iteration: 2, compression: { ...compression, status: 'FAILED', tokensAfter: null } },
    { kind: 'tool', iteration: 2, state: 'success', tool: { ...tool, id: 'b', name: 'git_diff' } },
    { kind: 'compression', iteration: 3, compression: { ...compression, status: 'COMPLETED', tokensAfter: 1110 } },
  ] }];
  await open();
  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(card.textContent).toContain('2 次工具调用');
  expect(card.textContent).toContain('2 次压缩');
  fireEvent.click(screen.getByText('需求分析'));
  expect(screen.getAllByRole('status', { name: '上下文压缩' })).toHaveLength(2);
  expect(card.textContent).toMatch(/git_read.*压缩失败.*原上下文.*git_diff.*已压缩上下文/s);
});

it('shows live node progress outside the collapsed trace and keeps tool details under the owning node', async () => {
  const node = { instanceId: 'w', workflowName: 'dbt-modeling', nodeId: 'spec', visitId: 'v', status: 'RUNNING', output: null };
  const tool = { id: 'c', name: 'git_read', arguments: '{"path":"orders.sql"}', result: null, error: false, durationMs: null, visitId: 'v' };
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start(stream) { controller = stream; } });
  const push = (event: Record<string, unknown>) => controller.enqueue(new TextEncoder().encode(sseLine(event)));
  vi.mocked(apiFetch).mockResolvedValue(new Response(body, { headers }));
  await open();
  await send();
  push({ type: 'WORKFLOW_NODE', node });
  push({ type: 'TOOL_STARTED', tool });

  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(card.closest('.trace-body')).toBeNull();
  expect(card.textContent).toContain('需求分析');
  const row = screen.getByText('git_read', { selector: 'summary span' }).closest('details')!;
  expect(row.parentElement?.closest('details')?.open).toBe(true);
  expect(row.querySelector('summary')?.textContent).toContain('执行中');

  push({ type: 'TOOL_COMPLETED', tool: { ...tool, result: '已读取订单', durationMs: 17 } });
  push({ type: 'WORKFLOW_NODE', node: { ...node, status: 'COMPLETED', output: '需求已确认' } });
  push({ type: 'WORKFLOW_NODE', node: { ...node, nodeId: 'review', visitId: 'r', status: 'RUNNING' } });
  push({ type: 'WORKFLOW_NODE', node: { ...node, nodeId: 'review', visitId: 'r', status: 'WAITING' } });
  push({ type: 'COMPLETED', status: 'COMPLETED', text: '是否保留？' });
  controller.close();
  await screen.findByText('是否保留？');
  expect(card.textContent).toContain('等待审阅');
  expect(card.textContent).toContain('人工审阅');
  expect(card.textContent).toContain('已完成');
  expect(screen.getAllByText('需求分析')).toHaveLength(1);
  fireEvent.click(screen.getByText('需求分析'));
  fireEvent.click(screen.getByText('git_read', { selector: 'summary span' }));
  expect(card.textContent).toContain('orders.sql');
  expect(card.textContent).toContain('已读取订单');
  expect(card.textContent).toContain('需求已确认');
});

it('restores a single workflow across replies, keeping repeated visits and their tools separate', async () => {
  const node = { instanceId: 'w', workflowName: 'dbt-modeling', nodeId: 'draft', visitId: 'draft1', status: 'COMPLETED', output: '草稿一' } as const;
  const tool = { id: 'same', arguments: '{}', name: 'git_edit', durationMs: 15, error: false };
  const reply = { role: 'assistant', phase: 'model', state: 'completed', note: null } as const;
  snapshot.messages = [
    { ...reply, id: 'r1', parts: [
      { kind: 'workflow', iteration: 0, node },
      { kind: 'tool', iteration: 1, tool: { ...tool, visitId: 'draft1', result: '第一版' }, state: 'success' },
      { kind: 'workflow', iteration: 0, node: { ...node, nodeId: 'review', visitId: 'review', status: 'WAITING', output: null } },
      { kind: 'text', iteration: 1, text: '请审阅' },
    ] },
    { role: 'user', id: 'u2', content: '改一下' },
    { ...reply, id: 'r2', parts: [
      { kind: 'workflow', iteration: 0, node: { ...node, nodeId: 'review', visitId: 'review', output: '调整订单粒度' } },
      { kind: 'workflow', iteration: 0, node: { ...node, visitId: 'draft2', output: '草稿二', status: 'FAILED' } },
      { kind: 'tool', iteration: 1, tool: { ...tool, visitId: 'draft2', result: '写入失败', error: true }, state: 'error' },
      { kind: 'tool', iteration: 2, tool: { ...tool, name: 'git_list', result: '普通工具' }, state: 'success' },
    ] },
  ];
  await open();
  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(screen.getAllByText('人工审阅')).toHaveLength(1);
  expect(card.textContent).not.toContain('等待审阅');
  expect(card.textContent).toContain('执行失败');
  expect(card.textContent).not.toContain('git_list');
  const [first, second] = screen.getAllByText('草稿生成');
  fireEvent.click(first);
  expect(first.closest('li')?.textContent).toContain('第一版');
  expect(first.closest('li')?.textContent).not.toContain('写入失败');
  expect(second.closest('li')?.textContent).toContain('写入失败');
  expect(screen.getAllByText('git_edit', { selector: 'summary span' })).toHaveLength(2);
  expect(screen.getByText('git_list', { selector: 'summary span' }).closest('.trace-body')).not.toBeNull();
});

it('updates the waiting question and queued tools as soon as a node resumes', async () => {
  const node = { instanceId: 'w', workflowName: 'dbt-modeling', nodeId: 'spec', visitId: 'v', output: null };
  const ask = { id: 'q', name: 'ask_user', arguments: '{}', result: null, durationMs: null, error: false, visitId: 'v' };
  const read = { ...ask, id: 'r', name: 'git_read' };
  snapshot.messages = [
    { role: 'assistant', id: 'r1', state: 'completed', phase: 'tool', note: null, parts: [
      { kind: 'workflow', iteration: 1, node: { ...node, status: 'WAITING' } },
      { kind: 'tool', iteration: 1, tool: { ...read, result: '原始记录', durationMs: 2 }, state: 'success' },
      { kind: 'tool', iteration: 2, tool: ask, state: 'pending' },
      { kind: 'tool', iteration: 2, tool: read, state: 'unknown' },
    ] },
    { role: 'user', id: 'u2', content: '按订单' },
    { role: 'assistant', id: 'r2', state: 'streaming', phase: 'tool', note: null, parts: [
      { kind: 'workflow', iteration: 0, node: { ...node, status: 'RUNNING' } },
      { kind: 'tool', iteration: 0, tool: { ...ask, result: '按订单', durationMs: 0 }, state: 'success' },
      { kind: 'tool', iteration: 0, tool: read, state: 'running' },
    ] },
  ];
  await open();
  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(card.textContent).toContain('3 次工具调用');
  expect(card.textContent).not.toContain('等待回答');
  expect(card.textContent).not.toContain('结果未确认');
  expect(card.textContent).toContain('原始记录');
  expect(card.textContent).toContain('按订单');
});

it('renders legacy results as Markdown and leaves unassigned calls in the original reply', async () => {
  snapshot.messages = [{ id: 'r1', role: 'assistant', phase: 'model', state: 'completed', note: null, parts: [
    { kind: 'tool', iteration: 1, state: 'success', tool: {
      id: 'old', name: 'git_read', arguments: '{}', result: '未归类', durationMs: 5, error: false,
    } },
    { kind: 'workflow', iteration: 0, node: { instanceId: 'old', workflowName: 'dbt-modeling', nodeId: 'plan',
      visitId: 'old-plan', status: 'RECORDED', output: '## 订单建模计划\n\n**订单**为粒度' } },
  ] }];
  await open();
  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(card.textContent).toContain('历史快照');
  expect(card.textContent).not.toContain('已完成');
  expect(card.textContent).not.toContain('git_read');
  fireEvent.click(screen.getByText('开发规划'));
  expect(screen.getByRole('heading', { name: '订单建模计划' })).toBeTruthy();
  expect(screen.getByText('订单', { selector: 'strong' })).toBeTruthy();
});

it('keeps the latest calls in sight on a long running node and lets the user expand earlier calls', async () => {
  snapshot.messages = [{ id: 'r1', role: 'assistant', phase: 'tool', state: 'streaming', note: null, parts: [
    { kind: 'workflow', iteration: 0, node: { instanceId: 'w', workflowName: 'dbt-modeling', nodeId: 'draft',
      visitId: 'draft', status: 'RUNNING', output: null } },
    ...Array.from({ length: 20 }, (_, i) => ({
      kind: 'tool' as const, iteration: i + 1, state: 'success' as const, tool: {
        id: String(i), visitId: 'draft', name: 'tool_' + i, arguments: '{}', result: '已完成', durationMs: 10, error: false,
      },
    })),
  ] }];
  await open();
  const card = await screen.findByRole('region', { name: 'dbt 建模工作流' });
  expect(card.textContent).toContain('tool_19');
  expect(card.textContent).not.toContain('tool_0');
  fireEvent.click(screen.getByRole('button', { name: /显示前.*次调用/ }));
  expect(card.textContent).toContain('tool_0');
});

it('renders single-node exploration workflows as clean process cards and falls back for custom workflows', async () => {
  snapshot.messages = [{ id: 'r1', role: 'assistant', phase: 'model', state: 'completed', note: null, parts: [
    { kind: 'workflow', iteration: 1, node: {
      instanceId: 'exp-1', workflowName: 'repo-explorer', nodeId: 'explore',
      visitId: 'v-repo', status: 'COMPLETED', output: '定位到 `models/marts/orders.sql`',
    } },
    { kind: 'tool', iteration: 1, state: 'success', tool: {
      id: 'g1', visitId: 'v-repo', name: 'git_search', arguments: '{"query":"orders"}',
      result: 'matched', durationMs: 18, error: false,
    } },
    { kind: 'workflow', iteration: 2, node: {
      instanceId: 'exp-2', workflowName: 'data-explorer', nodeId: 'explore',
      visitId: 'v-data', status: 'WAITING', output: null,
    } },
    { kind: 'workflow', iteration: 3, node: {
      instanceId: 'custom-1', workflowName: 'adhoc-audit', nodeId: 'scan',
      visitId: 'v-custom', status: 'COMPLETED', output: '完成',
    } },
    { kind: 'workflow', iteration: 4, node: {
      instanceId: 'proto-1', workflowName: 'toString', nodeId: 'constructor',
      visitId: 'v-proto', status: 'COMPLETED', output: '原型属性安全',
    } },
  ] }];
  await open();

  const repoCard = await screen.findByRole('region', { name: '仓库与模型探查' });
  expect(repoCard.textContent).toContain('1 个节点 · 1 次工具调用');
  expect(repoCard.textContent).toContain('探查仓库资产');
  fireEvent.click(screen.getByText('探查仓库资产'));
  expect(repoCard.textContent).toContain('models/marts/orders.sql');
  expect(repoCard.textContent).toContain('git_search');

  const dataCard = await screen.findByRole('region', { name: '数据与口径探查' });
  expect(dataCard.textContent).toContain('探查数据与口径');
  expect(dataCard.textContent).toContain('等待回答');

  const customCard = await screen.findByRole('region', { name: 'adhoc-audit 工作流' });
  expect(customCard.textContent).toContain('scan');

  const protoCard = await screen.findByRole('region', { name: 'toString 工作流' });
  expect(protoCard.textContent).toContain('constructor');
});
