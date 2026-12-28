import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { apiFetch, apiJson } from './api';
import App from './App';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
}));

function openApp() {
  return render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />);
}

beforeEach(() => {
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  vi.mocked(apiJson).mockImplementation(async path => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return [{ sessionId: 'recent', title: '最近会话' }];
    const id = path.split('/').at(-1);
    return { id, title: '会话 ' + id, messages: [{ id: 'm', role: 'user', content: '消息 ' + id }] };
  });
});

afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
  vi.resetAllMocks();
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
