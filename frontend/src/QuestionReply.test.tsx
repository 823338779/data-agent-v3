// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import App from './App';
import type { PendingQuestion } from './types';
import { invalidateIdentity } from './api';

const sessionId = 'saved-analysis';
const question = {
  interruptionId: 'i1',
  toolCallId: 'k7',
  question: '需要查询哪一周？',
  options: ['本周', '上周'],
};
const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), {
  status, headers: { 'Content-Type': 'application/json' },
});
const completed = (id: string, pendingQuestion?: typeof question) => new Response(
  'event: COMPLETED\ndata: ' + JSON.stringify({
    type: 'COMPLETED', sessionId: id, iteration: 1, text: pendingQuestion?.question ?? '本轮回复',
    status: 'COMPLETED', tool: null, pendingQuestion,
  }) + '\n\n', { headers: { 'Content-Type': 'text/event-stream' } },
);
const unsuccessful = (type: 'ERROR' | 'COMPLETED', status: 'FAILED' | 'ITERATION_LIMIT') => new Response(
  'event: ' + type + '\ndata: ' + JSON.stringify({ type, sessionId, iteration: 1, text: '本轮未完成', tool: null, status })
    + '\n\n', { headers: { 'Content-Type': 'text/event-stream' } },
);

let container: HTMLDivElement;
let root: ReturnType<typeof createRoot>;
let snapshot: PendingQuestion | undefined;
let title: string;
let renameStatus: number;
const renameRequests = vi.fn<(body: unknown, csrf: string | null) => void>();
type ReplyRequest = { sessionId: string; message: string; feedback?: { interruptionId: string; toolCallId: string } };
let stream: (body: ReplyRequest) => Response | Promise<Response>;
let requests = vi.fn<(body: ReplyRequest) => void>();

beforeEach(async () => {
  invalidateIdentity();
  snapshot = question;
  title = '历史分析';
  renameStatus = 200;
  renameRequests.mockClear();
  stream = ({ sessionId: id }) => completed(id);
  requests.mockClear();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }));
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    if (path === '/api/config') return json({ configured: true, model: 'test', baseUrl: 'http://test', maxIterations: 8, missing: [], tools: [] });
    if (path === '/api/auth/csrf') return json({ token: 'token', headerName: 'X-CSRF-TOKEN' });
    if (path === '/api/conversations') return json([{ sessionId, title }]);
    if (path === '/api/conversations/' + sessionId) return json({
      id: sessionId, title, pendingQuestion: snapshot,
      messages: [{ role: 'user', id: 'earlier-message', content: '分析销售额' }, {
        role: 'assistant', id: 'earlier-answer', state: 'completed', phase: 'model', note: null,
        parts: [{ kind: 'text', iteration: 1, text: snapshot?.question ?? '已结束' }],
      }],
    });
    if (path === '/api/conversations/' + sessionId + '/title' && options.method === 'PUT') {
      const body = JSON.parse(options.body as string);
      renameRequests(body, new Headers(options.headers).get('X-CSRF-TOKEN'));
      if (renameStatus !== 200) return json({ code: 'HISTORY_UNAVAILABLE', message: '暂时无法保存标题。' }, renameStatus);
      title = body.title;
      return json({ title });
    }
    if (path === '/api/chat/stream') {
      const body = JSON.parse(options.body as string);
      requests(body);
      return stream(body);
    }
    throw new Error(path);
  }));
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
  await act(async () => root.render(<App account={{ userId: 'alice', username: 'alice' }} onLogout={() => {}} />));
});

afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
  vi.unstubAllGlobals();
});

function click(label: string) {
  return act(async () => {
    const button = [...container.querySelectorAll('button')]
      .find(item => item.textContent?.includes(label) || item.getAttribute('aria-label') === label);
    expect(button).toBeDefined();
    button!.click();
  });
}

function type(value: string) {
  return act(async () => {
    const input = container.querySelector('textarea')!;
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
}

it('用 SSE 问题的标识提交选项，完成后恢复普通消息', async () => {
  stream = ({ sessionId: id }) => completed(id, question);
  await type('分析销售额');
  await click('发送消息');
  const id = requests.mock.calls[0][0].sessionId;
  expect(requests).toHaveBeenNthCalledWith(1, { sessionId: id, message: '分析销售额' });
  expect(container.textContent?.split(question.question)).toHaveLength(2);
  stream = ({ sessionId: id }) => completed(id);
  await click('本周');
  expect(requests).toHaveBeenNthCalledWith(2, {
    sessionId: id, message: '本周', feedback: { interruptionId: 'i1', toolCallId: 'k7' },
  });
  expect(container.textContent).not.toContain('上周');
  await type('另一个问题');
  await click('发送消息');
  expect(requests).toHaveBeenNthCalledWith(3, { sessionId: id, message: '另一个问题' });
});

it('普通问题只展示工具给出的选项', async () => {
  snapshot = { ...question, options: ['按周', '按月'] };
  await click('历史分析');
  expect([...container.querySelectorAll('.assistant-content [role="group"] button')].map(button => button.textContent))
    .toEqual(['按周', '按月']);
});

it.each([['revise', '修改草稿'], ['changeSpec', '变更需求']] as const)(
  '审阅动作 %s 需要输入意见并随本版标识提交', async (action, label) => {
    snapshot = { ...question, options: [], kind: 'review', actions: ['keepDraft', 'revise', 'changeSpec'] };
    await click('历史分析');
    expect(container.textContent).not.toContain('提交当前草稿');
    await click(label);
    expect(requests).not.toHaveBeenCalled();
    await type('按退款发生日');
    await click(label);
    expect(requests).toHaveBeenCalledWith({ sessionId, message: '按退款发生日',
      feedback: { interruptionId: 'i1', toolCallId: 'k7', action } });
  });

it.each([['commit', '提交当前草稿'], ['keepDraft', '保留草稿'], ['lookupCommit', '查询提交结果']] as const)(
  '服务端允许的 %s 按钮发送明确动作', async (action, label) => {
    snapshot = { ...question, options: [], kind: action === 'lookupCommit' ? 'lookup' : 'review', actions: [action] };
    await click('历史分析');
    await click(label);
    expect(requests).toHaveBeenCalledWith({ sessionId, message: label,
      feedback: { interruptionId: 'i1', toolCallId: 'k7', action } });
  });

it('用历史问题的相同标识提交所选时段', async () => {
  await click('历史分析');
  expect(container.textContent).toContain(question.question);
  await click('上周');
  expect(requests).toHaveBeenCalledWith({
    sessionId, message: '上周', feedback: { interruptionId: 'i1', toolCallId: 'k7' },
  });
});

it('冲突后刷新问题并保留草稿，用户再次发送时使用刷新后的标识', async () => {
  await click('历史分析');
  await type('按华东门店查');
  snapshot = { ...question, interruptionId: 'i2', question: '需要查看哪家门店？' };
  stream = () => json({ code: 'CONFLICT', message: '问题已过期' }, 409);
  await click('发送消息');
  expect(container.textContent).toContain(snapshot.question);
  expect(container.querySelector('textarea')!.value).toBe('按华东门店查');
  expect(requests).toHaveBeenCalledTimes(1);
  stream = ({ sessionId: id }) => completed(id);
  await click('发送消息');
  expect(requests).toHaveBeenNthCalledWith(2, {
    sessionId, message: '按华东门店查', feedback: { interruptionId: 'i2', toolCallId: 'k7' },
  });
});

it('后台会话收到冲突时只刷新发起回复的会话', async () => {
  await click('历史分析');
  await type('按华东门店查');
  let rejectReply!: (response: Response) => void;
  stream = () => new Promise(resolve => { rejectReply = resolve; });
  await click('发送消息');
  await click('新建对话');
  await type('新对话草稿');
  snapshot = { ...question, interruptionId: 'i2', question: '需要查看哪家门店？' };
  await act(async () => rejectReply(json({ code: 'CONFLICT', message: '问题已过期' }, 409)));
  expect(container.textContent).not.toContain(snapshot.question);
  expect(container.querySelector('textarea')!.value).toBe('新对话草稿');
  await click('历史分析');
  expect(container.textContent).toContain(snapshot.question);
  expect(container.querySelector('textarea')!.value).toBe('按华东门店查');
});

it('漏收终态时先重读历史，已回答的问题无法再次提交', async () => {
  await click('历史分析');
  await type('上周');
  stream = () => {
    snapshot = undefined;
    return new Response('', { headers: { 'Content-Type': 'text/event-stream' } });
  };
  await click('发送消息');
  expect(container.querySelector('.pending-options')).toBeNull();
  expect(container.textContent).toContain('已结束');
  expect(container.querySelector('textarea')!.value).toBe('上周');
  expect(requests).toHaveBeenCalledTimes(1);
});

it.each([
  ['提交当前草稿', 'review', 'commit', 'ERROR', 'FAILED'],
  ['查询提交结果', 'lookup', 'lookupCommit', 'COMPLETED', 'ITERATION_LIMIT'],
  ['上周', null, null, 'ERROR', 'FAILED'],
] as const)('受理“%s”后本轮未完成，刷新历史并移除已消费的问题', async (label, kind, action, event, status) => {
  snapshot = action ? { ...question, kind, actions: [action], options: [] } : question;
  await click('历史分析');
  stream = () => {
    snapshot = undefined;
    return unsuccessful(event, status);
  };
  await click(label);
  expect(container.textContent).toContain('已结束');
  expect(container.querySelector('.pending-options')).toBeNull();
  await type('新的问题');
  await click('发送消息');
  expect(requests).toHaveBeenNthCalledWith(2, { sessionId, message: '新的问题' });
});

it('普通聊天答复失败且服务器保留待答问题时，可以重答原问题', async () => {
  await click('历史分析');
  stream = () => unsuccessful('ERROR', 'FAILED');
  await click('本周');
  stream = () => completed(sessionId);
  await click('上周');
  expect(requests).toHaveBeenNthCalledWith(2, {
    sessionId, message: '上周', feedback: { interruptionId: question.interruptionId, toolCallId: question.toolCallId },
  });
});


function typeTitle(value: string) {
  return act(async () => {
    const input = container.querySelector<HTMLInputElement>('input[aria-label="会话标题"]')!;
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
}

it('保存会话标题后同步顶部和历史列表，继续提问时仍使用同一个 ID', async () => {
  await click('历史分析');
  await click('重命名');
  await typeTitle('   华东销售周报   ');
  await click('保存');
  expect(renameRequests).toHaveBeenCalledExactlyOnceWith({ title: '华东销售周报' }, 'token');
  expect(container.querySelector('.topbar h1')?.textContent).toBe('华东销售周报');
  expect(container.querySelector('.conversation-link')?.textContent).toBe('华东销售周报');
  expect(container.textContent).toContain('分析销售额');
  await click('上周');
  expect(requests.mock.calls[0][0].sessionId).toBe(sessionId);
});

it('保存失败时保留编辑内容，取消不会改标题', async () => {
  await click('历史分析');
  await click('重命名');
  await typeTitle('   ');
  expect([...container.querySelectorAll('button')].find(button => button.textContent === '保存')?.disabled).toBe(true);
  await typeTitle('新标题');
  renameStatus = 503;
  await click('保存');
  expect(container.querySelector('[role="alert"]')?.textContent).toBe('暂时无法保存标题。');
  expect(container.querySelector<HTMLInputElement>('input[aria-label="会话标题"]')?.value).toBe('新标题');
  await click('取消');
  expect(container.querySelector('.topbar h1')?.textContent).toBe('历史分析');
});

it('普通提问丢失 SSE 终态后从历史恢复，不重发或显示为已停止', async () => {
  snapshot = undefined;
  await click('历史分析');
  await type('继续分析');
  stream = () => new Response('', { headers: { 'Content-Type': 'text/event-stream' } });
  await click('发送消息');
  expect(requests).toHaveBeenCalledExactlyOnceWith({ sessionId, message: '继续分析' });
  expect(container.textContent).toContain('已结束');
  expect(container.textContent).not.toContain('已停止');
  expect(container.querySelector('.response-progress')).toBeNull();
});
