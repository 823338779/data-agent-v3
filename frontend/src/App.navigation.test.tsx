import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { apiFetch, apiJson } from './api';
import App from './App';
import type { RecentConversation } from './history';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
}));

let recent: RecentConversation[];

function openApp() {
  return render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />);
}

beforeEach(() => {
  recent = [{ sessionId: 'recent', title: '最近会话' }];
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  vi.mocked(apiJson).mockImplementation(async path => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return recent;
    const id = path.split('/').at(-1);
    const item = recent.find(row => row.sessionId === id);
    return { id, title: item?.title ?? '会话 ' + id, gitBranch: item?.gitBranch,
      messages: [{ id: 'm', role: 'user', content: '消息 ' + id }] };
  });
});

afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

it('groups recent conversations by locked repository and branch without opening their messages', async () => {
  const main = { repositoryName: 'org/shop', branchName: 'main' };
  recent = [
    { sessionId: 'orders', title: '订单核对', gitBranch: main },
    { sessionId: 'items', title: '商品明细', gitBranch: { ...main, branchName: 'feat/items' } },
    { sessionId: 'sales', title: '销售统计', gitBranch: { ...main } },
    { sessionId: 'legacy', title: '旧仓库', gitBranch: { repositoryName: 'org/legacy', branchName: 'main' } },
    { sessionId: 'chat', title: '日常问答' },
  ];
  openApp();
  const nav = within(screen.getByRole('navigation', { name: '历史会话' }));
  await nav.findByText('日常问答');
  const titles = (name: string) => within(nav.getByRole('list', { name })).getAllByRole('button').map(b => b.title);
  expect(titles('org/shop / main')).toEqual(['订单核对', '销售统计']);
  expect(titles('org/shop / feat/items')).toEqual(['商品明细']);
  expect(titles('org/legacy / main')).toEqual(['旧仓库']);
  expect(titles('未绑定分支')).toEqual(['日常问答']);
  expect(vi.mocked(apiJson).mock.calls.some(([url]) => url.startsWith('/api/conversations/'))).toBe(false);

  const group = nav.getByRole('button', { name: /org\/shop \/ main.*2/ });
  fireEvent.click(group);
  expect(group.getAttribute('aria-expanded')).toBe('false');
  expect(nav.queryByRole('button', { name: '销售统计' })).toBeNull();
  fireEvent.click(nav.getByRole('button', { name: '旧仓库' }));
  await screen.findByText('消息 legacy');
  expect(group.getAttribute('aria-expanded')).toBe('false');
  fireEvent.click(group);
  fireEvent.click(nav.getByRole('button', { name: '销售统计' }));
  await screen.findByText('消息 sales');
  expect(nav.getByRole('button', { name: '销售统计', current: 'page' })).toBeTruthy();
  expect(window.location.pathname).toBe('/chat/sales');
});

it('reveals the server-selected default branch while a new conversation is streaming', async () => {
  const gitBranch = { repositoryName: 'org/shop', branchName: 'main' };
  recent = [{ sessionId: 'existing', title: '之前的问题', gitBranch }];
  openApp();
  const nav = within(screen.getByRole('navigation', { name: '历史会话' }));
  await nav.findByText('之前的问题');
  fireEvent.click(nav.getByRole('button', { name: /main/ }));
  vi.mocked(apiFetch).mockImplementationOnce(async (_, options) => {
    const { sessionId, message } = JSON.parse(String(options!.body));
    recent = [{ sessionId, title: message, gitBranch }, ...recent];
    return new Response(new ReadableStream(), { headers: { 'Content-Type': 'text/event-stream' } });
  });
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '新问题' } });
  fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  const group = within(await nav.findByRole('list', { name: 'org/shop / main' }));
  expect(group.getByRole('button', { current: 'page' }).title).toBe('新问题');
  expect(group.getByLabelText('正在回复')).toBeTruthy();
  expect(nav.queryByText('未绑定分支')).toBeNull();
  fireEvent.click(nav.getByRole('button', { name: /main/ }));
  expect(nav.getByRole('button', { name: /main.*正在回复/, expanded: false })).toBeTruthy();
});

it('keeps an unbound conversation distinct from a conversation locked to main', async () => {
  openApp();
  const group = await screen.findByRole('list', { name: '未绑定分支' });
  fireEvent.click(within(group).getByRole('button', { name: '最近会话' }));
  await screen.findByText('消息 recent');
  const chat = within(screen.getByRole('main'));
  expect(chat.queryByRole('button', { name: 'main' })).toBeNull();
  expect(chat.getByRole('button', { name: '未绑定分支' })).toHaveProperty('disabled', true);
});

it('uses the chat request session ID in the path and keeps unrelated URL parts', async () => {
  window.history.replaceState(null, '', '/?view=full&sessionId=stale#chat');
  const length = window.history.length;
  openApp();
  await screen.findByText('最近会话');
  const path = window.location.pathname;
  expect(path).toMatch(/^\/chat\/[a-f\d-]{36}$/);
  expect(window.location.search).toBe('?view=full');
  expect(window.location.hash).toBe('#chat');
  expect(window.history.length).toBe(length);

  vi.mocked(apiFetch).mockRejectedValueOnce(new Error('测试请求已结束'));
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '问题' } });
  fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  await screen.findByText('测试请求已结束');
  const request = vi.mocked(apiFetch).mock.calls[0][1]!;
  expect(path).toBe('/chat/' + JSON.parse(String(request.body)).sessionId);
  fireEvent.click(screen.getByRole('button', { name: '新建对话' }));
  expect(window.location.pathname).not.toBe(path);
  expect(window.location.pathname).toMatch(/^\/chat\/[a-f\d-]{36}$/);
});

it('keeps Enter for the IME and Shift+Enter for newlines before submitting a prompt', async () => {
  openApp();
  await screen.findByText('最近会话');
  const input = screen.getByRole('textbox');
  fireEvent.click(screen.getByRole('button', { name: '帮我计算 128 × 36' }));
  expect(input).toBe(document.activeElement);
  expect(input).toHaveProperty('value', '请帮我计算 128 × 36。');
  fireEvent.compositionStart(input);
  fireEvent.keyDown(input, { key: 'Enter' });
  fireEvent.compositionEnd(input);
  fireEvent.keyDown(input, { key: 'Enter', isComposing: true });
  fireEvent.keyDown(input, { key: 'Enter', keyCode: 229 });
  expect(fireEvent.keyDown(input, { key: 'Enter', shiftKey: true })).toBe(true);
  expect(apiFetch).not.toHaveBeenCalled();
  vi.mocked(apiFetch).mockRejectedValueOnce(new Error('测试请求已结束'));
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('测试请求已结束');
  expect(apiFetch).toHaveBeenCalledOnce();
});

it('opens a linked session outside the recent list and follows back and forward', async () => {
  window.history.replaceState(null, '', '/chat/older_1');
  openApp();
  await screen.findByText('消息 older_1');
  fireEvent.click(screen.getByRole('button', { name: '最近会话' }));
  await screen.findByText('消息 recent');
  expect(window.location.pathname).toBe('/chat/recent');
  expect(window.location.search).toBe('');

  window.history.back();
  await screen.findByText('消息 older_1');
  expect(window.location.pathname).toBe('/chat/older_1');
  window.history.forward();
  await screen.findByText('消息 recent');
  expect(window.location.pathname).toBe('/chat/recent');
});

it('keeps an unsent conversation usable on reload without requesting unsaved history', async () => {
  const first = openApp();
  await screen.findByText('最近会话');
  const path = window.location.pathname;
  first.unmount();
  openApp();
  await screen.findByText('从一个问题开始');
  await screen.findByText('最近会话');
  expect(path).toMatch(/^\/chat\//);
  expect(window.location.pathname).toBe(path);
  expect(vi.mocked(apiJson).mock.calls.some(([url]) => url.startsWith('/api/conversations/'))).toBe(false);
});

it('clears the current conversation path on logout', async () => {
  window.history.replaceState(null, '', '/chat/recent');
  const logout = vi.fn();
  render(<App account={{ userId: 'u', username: '用户' }} onLogout={logout} />);
  await screen.findByText('消息 recent');
  fireEvent.click(screen.getByRole('button', { name: '退出登录' }));
  expect(logout).toHaveBeenCalledOnce();
  expect(window.location.pathname).toBe('/');
});

it('loads a valid session ID even if it also names a JavaScript object property', async () => {
  window.history.replaceState(null, '', '/chat/constructor');
  openApp();
  await screen.findByText('消息 constructor');
  expect(screen.queryByText('请核对最新对话后再回复。草稿已保留。')).toBeNull();
});
