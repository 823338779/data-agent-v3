// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import App from './App';
import { invalidateIdentity } from './api';

const sessionId = 'saved-analysis';
const question = {
  interruptionId: 'i1',
  toolCallId: 'k7',
  question: '还要继续下钻吗？',
  options: ['不再下钻，直接总结', '退出分析'],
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

let container: HTMLDivElement;
let root: ReturnType<typeof createRoot>;
let snapshot: typeof question | undefined;
type ReplyRequest = { sessionId: string; message: string; feedback?: { interruptionId: string; toolCallId: string } };
let stream: (body: ReplyRequest) => Response | Promise<Response>;
let requests = vi.fn<(body: ReplyRequest) => void>();

beforeEach(async () => {
  invalidateIdentity();
  snapshot = question;
  stream = ({ sessionId: id }) => completed(id);
  requests.mockClear();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }));
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    if (path === '/api/config') return json({ configured: true, model: 'test', baseUrl: 'http://test', maxIterations: 8, missing: [], tools: [] });
    if (path === '/api/auth/csrf') return json({ token: 'token', headerName: 'X-CSRF-TOKEN' });
    if (path === '/api/conversations') return json([{ sessionId, title: '历史分析' }]);
    if (path === '/api/conversations/' + sessionId) return json({
      id: sessionId, title: '历史分析', pendingQuestion: snapshot,
      messages: [{ role: 'user', id: 'earlier-message', content: '分析销售额' }, {
        role: 'assistant', id: 'earlier-answer', state: 'completed', phase: 'model', note: null,
        parts: [{ kind: 'text', iteration: 1, text: snapshot?.question ?? '已结束' }],
      }],
    });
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

it('用 SSE 问题的标识提交总结，完成后恢复普通消息', async () => {
  stream = ({ sessionId: id }) => completed(id, question);
  await type('分析销售额');
  await click('发送消息');
  const id = requests.mock.calls[0][0].sessionId;
  expect(requests).toHaveBeenNthCalledWith(1, { sessionId: id, message: '分析销售额' });
  expect(container.textContent?.split(question.question)).toHaveLength(2);
  stream = ({ sessionId: id }) => completed(id);
  await click('不再下钻，直接总结');
  expect(requests).toHaveBeenNthCalledWith(2, {
    sessionId: id, message: '不再下钻，直接总结', feedback: { interruptionId: 'i1', toolCallId: 'k7' },
  });
  expect(container.textContent).not.toContain('退出分析');
  await type('另一个问题');
  await click('发送消息');
  expect(requests).toHaveBeenNthCalledWith(3, { sessionId: id, message: '另一个问题' });
});

it('用历史问题的相同标识提交退出', async () => {
  await click('历史分析');
  expect(container.textContent).toContain(question.question);
  await click('退出分析');
  expect(requests).toHaveBeenCalledWith({
    sessionId, message: '退出分析', feedback: { interruptionId: 'i1', toolCallId: 'k7' },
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

it('漏收终态时先重读历史，已退出的问题无法再次提交', async () => {
  await click('历史分析');
  await type('退出分析');
  stream = () => {
    snapshot = undefined;
    return new Response('', { headers: { 'Content-Type': 'text/event-stream' } });
  };
  await click('发送消息');
  expect(container.querySelector('.pending-question')).toBeNull();
  expect(container.textContent).toContain('已结束');
  expect(container.querySelector('textarea')!.value).toBe('退出分析');
  expect(requests).toHaveBeenCalledTimes(1);
});
