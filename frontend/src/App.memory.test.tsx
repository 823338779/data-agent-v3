import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ApiError } from './api';
import App from './App';

const { apiJson, apiFetch } = vi.hoisted(() => ({ apiJson: vi.fn(), apiFetch: vi.fn() }));
vi.mock('./api', async importOriginal => ({ ...await importOriginal<typeof import('./api')>(), apiJson, apiFetch }));

const question = '是否修改记忆？\n**金额** <img src=x>\n标签    偏好';
const pending = { toolCallId: 'm1', confirmationId: 'p1', question, options: [], kind: 'memory',
  actions: ['confirmMemoryUpdate', 'cancelMemory'], allowFreeText: false };
const tool = { id: 'm1', name: 'memory_upsert', arguments: '{}', result: null, error: false, durationMs: null };

function history(pendingQuestion: object | null = pending, state = 'pending', result: string | null = null, name = tool.name) {
  return { id: 's', title: '历史会话', pendingQuestion, messages: [
    { id: 'a', role: 'assistant', state: 'completed', phase: 'tool', note: null,
      parts: [{ kind: 'tool', iteration: 1, state, tool: { ...tool, name, result, error: state === 'error' } }] },
  ] };
}

function stream(sessionId: string, previousCall = false) {
  const events = [
    ...(previousCall ? [{ type: 'TOOL_COMPLETED', iteration: 1, status: null, tool: { ...tool, name: 'memory_search', result: '{"items":[]}' } }] : []),
    { type: 'TOOL_STARTED', iteration: previousCall ? 2 : 1, status: null, tool },
    { type: 'COMPLETED', iteration: previousCall ? 2 : 1, status: 'COMPLETED', pendingQuestion: pending, tool: null },
  ];
  const body = events.map(event => 'event: ' + event.type + '\ndata: '
    + JSON.stringify({ ...event, sessionId, text: null }) + '\n\n').join('');
  return new Response(body, { headers: { 'Content-Type': 'text/event-stream' } });
}

async function open(snapshot = history(), selectHistory = true) {
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  apiJson.mockImplementation(async (path: string) => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return [{ sessionId: 's', title: snapshot.title }];
    if (path === '/api/conversations/s') return snapshot;
    throw new Error(path);
  });
  render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />);
  const previous = await screen.findByText(snapshot.title);
  if (selectHistory) fireEvent.click(previous);
}

afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

it.each(['history', 'stream'])('rendersMemoryExactlyOnce via %s', async source => {
  await open(history(), source === 'history');
  if (source === 'stream') {
    apiFetch.mockImplementationOnce(async (_, request) => stream(JSON.parse(request.body).sessionId));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '记住偏好' } });
    fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  }
  const groups = await screen.findAllByRole('group', { name: /是否修改记忆/ });
  expect(groups).toHaveLength(1);
  expect(groups[0].textContent).toContain(question);
  expect(groups[0].querySelector('strong, img')).toBeNull();
  expect(screen.getByText('等待确认')).toBeTruthy();
  expect(screen.getByRole('textbox').hasAttribute('disabled')).toBe(true);
});

it('keeps earlier receipts completed when a later memory proposal reuses the call ID', async () => {
  await open(history(), false);
  apiFetch.mockImplementationOnce(async (_, request) => stream(JSON.parse(request.body).sessionId, true));
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '修改记忆' } });
  fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  await screen.findByRole('button', { name: '确认修改' });
  expect(screen.getByText('查询长期记忆')).toBeTruthy();
  expect(screen.getByText('保存长期记忆')).toBeTruthy();
  expect(screen.getAllByText('等待确认')).toHaveLength(1);
  expect(screen.getByText('已完成')).toBeTruthy();
});

it.each([
  ['确认新增', 'confirmMemoryCreate'], ['确认修改', 'confirmMemoryUpdate'],
  ['确认删除', 'confirmMemoryDelete'], ['取消', 'cancelMemory'],
])('sendsOnlyCurrentDecision %s and refreshes on 409', async (label, action) => {
  await open(history({ ...pending, actions: [action] }));
  const button = await screen.findByRole('button', { name: label });
  apiFetch.mockRejectedValueOnce(new ApiError(409, 'stale', '已过期'));
  apiJson.mockResolvedValueOnce(history(null, 'skipped', '{"status":"cancelled"}'));
  fireEvent.click(button);
  fireEvent.click(button);
  await screen.findByText('未执行');
  expect(screen.queryByRole('group', { name: /是否修改记忆/ })).toBeNull();
  expect(apiFetch).toHaveBeenCalledTimes(1);
  const body = JSON.parse(apiFetch.mock.calls[0][1].body);
  expect(body.message).toBe(label);
  expect(body.feedback).toEqual({ toolCallId: 'm1', confirmationId: 'p1', action });
});

it('requires a fresh click after the next memory proposal replaces the first', async () => {
  await open();
  const first = await screen.findByRole('button', { name: '确认修改' });
  const next = { ...pending, question: '第二条申请', toolCallId: 'm2', confirmationId: 'p2' };
  apiJson.mockResolvedValueOnce(history(next)).mockResolvedValueOnce(history(null, 'success', '{"status":"updated"}'));
  apiFetch.mockImplementation(async () => stream('s'));
  fireEvent.click(first);
  await screen.findByRole('group', { name: next.question });
  const second = screen.getByRole('button', { name: '确认修改' });
  fireEvent.click(second);
  expect(apiFetch).toHaveBeenCalledTimes(1);
  await waitFor(() => expect(second.hasAttribute('disabled')).toBe(false));
  fireEvent.click(second);
  await screen.findByText('已完成');
  expect(apiFetch).toHaveBeenCalledTimes(2);
  expect(JSON.parse(apiFetch.mock.calls[1][1].body).feedback)
    .toEqual({ toolCallId: 'm2', confirmationId: 'p2', action: 'confirmMemoryUpdate' });
});

it('keeps the workflow feedback format', async () => {
  await open(history({ question: '审阅', kind: 'review', options: [], actions: ['commit'], toolCallId: 'w1' }));
  apiFetch.mockResolvedValueOnce(stream('s'));
  fireEvent.click(await screen.findByRole('button', { name: '提交当前草稿' }));
  await waitFor(() => expect(apiJson.mock.calls.filter(([path]) => path === '/api/conversations/s')).toHaveLength(2));
  expect(JSON.parse(apiFetch.mock.calls[0][1].body).feedback).toEqual({ toolCallId: 'w1', action: 'commit' });
});

it('shows a direct memory write conflict even when the tool returned a normal receipt', async () => {
  await open(history(null, 'success', '{"status":"conflict","id":"x"}'));
  expect(await screen.findByText('保存长期记忆')).toBeTruthy();
  expect(screen.getByText('执行失败')).toBeTruthy();
  expect(screen.queryByText('已完成')).toBeNull();
});

it.each([['memory_upsert', '保存长期记忆'], ['memory_delete', '删除长期记忆'], ['memory', '长期记忆']])(
  'showsMemoryConflict for %s', async (name, label) => {
    await open(history(null, 'error', '{"status":"conflict","id":"x"}', name));
    expect(await screen.findByText(label)).toBeTruthy();
    expect(await screen.findByText('记忆已变化，请重新查询后再申请')).toBeTruthy();
  });
