// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import AccountApp from './AccountApp';
import { apiJson, invalidateIdentity } from './api';

vi.mock('./App', async () => {
  const { useState } = await import('react');
  return { default: ({ account, onLogout }: { account: { username: string }; onLogout: () => void }) => {
    const [draft, setDraft] = useState('');
    return <div><span>{account.username}</span><input aria-label="draft" value={draft} onChange={event => setDraft(event.target.value)} /><button onClick={() => setDraft('private draft')}>填写草稿</button><button onClick={onLogout}>退出登录</button></div>;
  } };
});

class TestChannel {
  static latest: TestChannel;
  onmessage?: (event: { data: string }) => void;
  postMessage = vi.fn();
  close = vi.fn();
  constructor() { TestChannel.latest = this; }
}

let container: HTMLDivElement;
let root: ReturnType<typeof createRoot>;
let username: string | null;
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

beforeEach(() => {
  invalidateIdentity();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('BroadcastChannel', TestChannel);
  username = 'alice';
  vi.stubGlobal('fetch', vi.fn(async (path: string) => {
    if (path === '/api/auth/csrf') return json({ token: 'csrf', headerName: 'X-CSRF-TOKEN' });
    if (path === '/api/auth/me') return username ? json({ userId: username, username }) : json({ code: 'AUTHENTICATION_REQUIRED', message: '请登录' }, 401);
    if (path === '/api/auth/logout') { username = null; return new Response(null, { status: 204 }); }
    return json({ code: 'AUTHENTICATION_REQUIRED', message: '请登录' }, 401);
  }));
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); vi.unstubAllGlobals(); });

it('跨标签页身份变更重建工作台并丢弃上一账号的输入草稿', async () => {
  await act(async () => root.render(<AccountApp />));
  expect(container.textContent).toContain('alice');
  await act(async () => (container.querySelector('button') as HTMLButtonElement).click());
  expect(container.querySelector('input')!.value).toBe('private draft');
  username = 'bob';
  await act(async () => TestChannel.latest.onmessage!({ data: 'identity-changed' }));
  expect(container.textContent).toContain('bob');
  expect(container.textContent).not.toContain('alice');
  expect(container.querySelector('input')!.value).toBe('');
  expect(TestChannel.latest.postMessage).not.toHaveBeenCalled();
});

it('退出清空工作台、展示登录页并只广播无秘密的身份变更通知', async () => {
  await act(async () => root.render(<AccountApp />));
  await act(async () => [...container.querySelectorAll('button')].find(button => button.textContent === '退出登录')!.click());
  expect(container.textContent).toContain('登录你的账号');
  expect(container.textContent).not.toContain('alice');
  expect(TestChannel.latest.postMessage).toHaveBeenCalledWith('identity-changed');
  expect(container.querySelector<HTMLInputElement>('#password')!.value).toBe('');
});

it('业务请求 401 立即卸载已登录的工作台', async () => {
  await act(async () => root.render(<AccountApp />));
  username = null;
  await act(async () => { await expect(apiJson('/api/conversations')).rejects.toMatchObject({ status: 401 }); });
  expect(container.textContent).toContain('登录你的账号');
  expect(container.textContent).not.toContain('alice');
});
