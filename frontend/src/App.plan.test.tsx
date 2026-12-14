import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { apiFetch, apiJson } from './api';
import App from './App';
import type { Conversation, ExecutionPlan } from './types';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
}));

const plan: ExecutionPlan = {
  planId: 'p', originRunId: 'r1', goal: '净销售额', version: 5, status: 'WAITING_USER', waitingRunId: 'run-2',
  todos: [{ id: '1', title: '核对净销售额口径', status: 'COMPLETED', note: '扣除退款' },
    { id: '2', title: '修改并审阅模型', status: 'IN_PROGRESS' }, { id: '3', title: '验证', status: 'PENDING' }],
};
const review = { toolCallId: 'q2', question: '确认？', options: [], actions: ['revise'] as ['revise'], kind: 'review' as const };
const history = (progress?: ExecutionPlan): Conversation => ({ id: 's', title: '历史',
  messages: [{ id: 'r1:assistant', role: 'assistant', parts: [], state: 'completed', phase: 'model', note: null, plan: progress }],
});
const headers = { 'Content-Type': 'text/event-stream' };
let snapshot: Conversation;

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
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '核对' } });
  const button = screen.getByRole('button', { name: '发送消息' });
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
}

it('shows the current todo across review turns', async () => {
  const events = [
    { type: 'PLAN_UPDATED', plan },
    { type: 'COMPLETED', pendingQuestion: review, pendingToolCallId: 'd1', text: '确认？', status: 'COMPLETED' },
  ];
  const stream = events.map(e => 'event: ' + e.type + '\ndata: ' +
    JSON.stringify({ sessionId: 's', iteration: 4, status: null, tool: null, text: null, ...e }) + '\n\n').join('');
  vi.mocked(apiFetch).mockResolvedValue(new Response(stream, { headers }));
  await open();
  await send();
  expect(await screen.findByText('已完成 1/3')).toBeTruthy();
  expect(screen.getAllByText('修改并审阅模型')).toHaveLength(1);
  expect(screen.getByText('等待你审阅模型草稿')).toBeTruthy();
});

it('answers the current round', async () => {
  snapshot = { ...history(plan), pendingQuestion: review };
  vi.mocked(apiFetch).mockRejectedValue(new Error('测试结束'));
  await open();
  const button = await screen.findByRole('button', { name: '修改草稿' });
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '改日期' } });
  fireEvent.click(button);
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  const body = JSON.parse(String(vi.mocked(apiFetch).mock.calls[0][1]!.body));
  expect(body.feedback).toEqual({ toolCallId: 'q2', action: 'revise', waitingRunId: 'run-2' });
});

it('renders skipped and blocked separately', async () => {
  snapshot = history({ ...plan, status: 'BLOCKED', waitingRunId: null, todos: [
    { id: '1', title: '核对', status: 'BLOCKED', note: '无权限' },
    { id: '2', title: '修改', status: 'SKIPPED', note: '已取消' },
  ] });
  await open();
  expect(await screen.findByText('已跳过')).toBeTruthy();
  expect(screen.getByText('受阻')).toBeTruthy();
  expect(screen.getByText('已完成 0/2')).toBeTruthy();
});

it('reloads history without resending', async () => {
  vi.mocked(apiFetch).mockImplementation(async () => {
    snapshot = { ...history(plan), pendingQuestion: review };
    return new Response('', { headers });
  });
  await open();
  await send();
  expect(await screen.findByText('核对净销售额口径')).toBeTruthy();
  expect(apiFetch).toHaveBeenCalledTimes(1);
  expect(screen.getAllByText('核对净销售额口径')).toHaveLength(1);
});

it('retries a stale history read after a reply without resubmitting', async () => {
  snapshot = { ...history(plan), pendingQuestion: review };
  const nextPlan = { ...plan, version: 7, waitingRunId: 'run-3' };
  const nextQuestion = { toolCallId: 'q3', question: '新的问题', options: ['使用新口径'] };
  const events = [
    { type: 'PLAN_UPDATED', plan: { ...plan, version: 6, status: 'RUNNING', waitingRunId: null } },
    { type: 'PLAN_UPDATED', plan: nextPlan },
    { type: 'COMPLETED', pendingQuestion: nextQuestion, text: '新的问题', status: 'COMPLETED' },
  ];
  const stream = events.map(e => 'event: ' + e.type + '\ndata: ' +
    JSON.stringify({ sessionId: 's', iteration: 3, status: null, tool: null, text: null, ...e }) + '\n\n').join('');
  vi.mocked(apiFetch).mockResolvedValue(new Response(stream, { headers }));
  await open();
  const button = await screen.findByRole('button', { name: '修改草稿' });
  vi.mocked(apiJson).mockResolvedValueOnce(snapshot);
  snapshot = { ...history(nextPlan), pendingQuestion: nextQuestion };
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '改日期' } });
  fireEvent.click(button);
  expect(await screen.findByRole('button', { name: '使用新口径' }, { timeout: 2400 })).toBeTruthy();
  expect(apiFetch).toHaveBeenCalledTimes(1);
});

it('keeps the legacy question protocol', async () => {
  snapshot = { ...history(), pendingQuestion: { question: '确定？', options: ['是'], toolCallId: 'old' } };
  vi.mocked(apiFetch).mockRejectedValue(new Error('结束'));
  await open();
  fireEvent.click(await screen.findByRole('button', { name: '是' }));
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(JSON.parse(String(vi.mocked(apiFetch).mock.calls[0][1]!.body)).feedback).toEqual({ toolCallId: 'old' });
});
