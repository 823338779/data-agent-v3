import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ApiError } from './api';
import App from './App';

const { apiJson, apiFetch } = vi.hoisted(() => ({ apiJson: vi.fn(), apiFetch: vi.fn() }));
vi.mock('./api', async importOriginal => ({ ...await importOriginal<typeof import('./api')>(), apiJson, apiFetch }));

const question = '是否修改记忆？\n**金额** <img src=x>\n标签    偏好';
const pending = { toolCallId: 'm1', question, options: ['确认修改', '取消'], allowFreeText: true };
const tool = { id: 'm1', name: 'memory_upsert', arguments: '{}', result: null, error: false, durationMs: null };

function history(pendingQuestion: object | null = pending, state = 'pending', result: string | null = null, name = tool.name) {
  return { id: 's', title: '历史会话', pendingQuestion, messages: [
    { id: 'a', role: 'assistant', state: 'completed', phase: 'tool', note: null,
      parts: [{ kind: 'tool', iteration: 1, state, tool: { ...tool, name, result, error: state === 'error' } }] },
  ] };
}

function stream(sessionId: string) {
  const events = [
    { type: 'TOOL_STARTED', iteration: 1, status: null, tool },
    { type: 'COMPLETED', iteration: 1, status: 'COMPLETED', pendingQuestion: pending, tool: null },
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

it('sends memory confirmation as an ordinary ask_user reply and refreshes on 409', async () => {
  await open(history(pending, 'pending', null, 'ask_user'));
  const button = await screen.findByRole('button', { name: '确认修改' });
  apiFetch.mockRejectedValueOnce(new ApiError(409, 'stale', '已过期'));
  apiJson.mockResolvedValueOnce(history(null, 'skipped', null, 'ask_user'));
  fireEvent.click(button);
  fireEvent.click(button);
  await screen.findByText('未执行');
  expect(screen.queryByRole('group', { name: /是否修改记忆/ })).toBeNull();
  expect(apiFetch).toHaveBeenCalledTimes(1);
  const body = JSON.parse(apiFetch.mock.calls[0][1].body);
  expect(body.message).toBe('确认修改');
  expect(body.feedback).toEqual({ toolCallId: 'm1' });
});

it('allows a follow-up even when an older question disabled free text', async () => {
  await open(history({ ...pending, allowFreeText: false }, 'pending', null, 'ask_user'));
  await screen.findByRole('button', { name: '确认修改' });
  const input = screen.getByRole('textbox', { name: '发送给 Agent 的消息' });
  expect(input.hasAttribute('disabled')).toBe(false);
  apiFetch.mockResolvedValueOnce(stream('s'));
  fireEvent.change(input, { target: { value: '会修改哪些内容？' } });
  fireEvent.keyDown(input, { key: 'Enter' });
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1));
  expect(JSON.parse(apiFetch.mock.calls[0][1].body)).toMatchObject({
    message: '会修改哪些内容？', feedback: { toolCallId: 'm1' },
  });
});

it.each(['click', 'type'])('sends the same review answer by %s', async mode => {
  await open(history({ question: '审阅', kind: 'review', options: [], actions: ['commit'], toolCallId: 'w1' }));
  apiFetch.mockResolvedValueOnce(stream('s'));
  const shortcut = await screen.findByRole('button', { name: '提交当前草稿' });
  if (mode === 'click') {
    fireEvent.click(shortcut);
  } else {
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '提交当前草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  }
  await waitFor(() => expect(apiJson.mock.calls.filter(([path]) => path === '/api/conversations/s')).toHaveLength(2));
  const body = JSON.parse(apiFetch.mock.calls[0][1].body);
  expect(body.message).toBe('提交当前草稿');
  expect(body.feedback).toEqual({ toolCallId: 'w1' });
});

it('includes the draft comment in the text of a revision shortcut', async () => {
  await open(history({ question: '审阅', kind: 'review', options: [], actions: ['revise'], toolCallId: 'w1' }));
  const shortcut = await screen.findByRole('button', { name: '修改草稿' });
  apiFetch.mockResolvedValueOnce(stream('s'));
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '补注释' } });
  fireEvent.click(shortcut);
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1));
  const body = JSON.parse(apiFetch.mock.calls[0][1].body);
  expect(body.message).toBe('修改草稿：补注释');
  expect(body.feedback).toEqual({ toolCallId: 'w1' });
});

it('allows follow-up questions while a workflow is waiting for a decision', async () => {
  await open(history({ question: '查询？', kind: 'lookup', options: [], actions: ['lookupCommit'], toolCallId: 'w2' }));
  await screen.findByRole('button', { name: '查询提交结果' });
  apiFetch.mockResolvedValueOnce(stream('s'));
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '为什么结果不确定？' } });
  fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1));
  expect(JSON.parse(apiFetch.mock.calls[0][1].body)).toMatchObject({
    message: '为什么结果不确定？', feedback: { toolCallId: 'w2' },
  });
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

it('renders startWorkflow confirmation actions and posts toolCallId feedback on confirm', async () => {
  const startWorkflowSnapshot = {
    id: 's',
    title: '历史会话',
    pendingQuestion: {
      toolCallId: 'wf-call-1',
      question: '即将启动工作流 dbt-modeling',
      options: [],
      kind: 'startWorkflow',
      actions: ['confirmWorkflow', 'cancelWorkflow'],
      allowFreeText: true,
    },
    messages: [{
      id: 'a',
      role: 'assistant',
      state: 'completed',
      phase: 'tool',
      note: null,
      parts: [{
        kind: 'tool',
        iteration: 1,
        state: 'pending',
        tool: { id: 'wf-call-1', name: 'startWorkFlow', arguments: '{"workflow":"dbt-modeling","request":"新建订单模型"}', result: null, error: false, durationMs: null },
      }],
    }],
  };
  await open(startWorkflowSnapshot);
  const confirmButton = await screen.findByRole('button', { name: '确认启动工作流' });
  expect(screen.getByRole('button', { name: '取消启动' })).toBeTruthy();
  apiFetch.mockResolvedValueOnce(stream('s'));
  fireEvent.click(confirmButton);
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1));
  const body = JSON.parse(apiFetch.mock.calls[0][1].body);
  expect(body.message).toBe('确认启动工作流');
  expect(body.feedback).toEqual({ toolCallId: 'wf-call-1' });
});
