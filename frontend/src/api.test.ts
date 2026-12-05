import { afterEach, beforeEach, expect, it, vi } from 'vitest';

let api: typeof import('./api');
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

beforeEach(async () => { vi.resetModules(); api = await import('./api'); });
afterEach(() => vi.unstubAllGlobals());

it('为注册、登录和退出发送 CSRF，并在登录和退出后重新获取', async () => {
  const fetch = vi.fn().mockResolvedValueOnce(json({ token: 'before', headerName: 'X-CSRF-TOKEN' }))
    .mockResolvedValueOnce(json({ userId: 'a', username: 'alice' }, 201))
    .mockResolvedValueOnce(json({ userId: 'a', username: 'alice' }))
    .mockResolvedValueOnce(json({ token: 'logged-in', headerName: 'X-CSRF-TOKEN' }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(json({ token: 'logged-out', headerName: 'X-CSRF-TOKEN' }));
  vi.stubGlobal('fetch', fetch);
  await api.register('alice', 'password');
  await api.login('alice', 'password');
  await api.logout();
  expect(fetch.mock.calls.map(([url]) => url)).toEqual(['/api/auth/csrf', '/api/auth/register', '/api/auth/login', '/api/auth/csrf', '/api/auth/logout', '/api/auth/csrf']);
  expect(new Headers(fetch.mock.calls[1][1].headers).get('X-CSRF-TOKEN')).toBe('before');
  expect(new Headers(fetch.mock.calls[4][1].headers).get('X-CSRF-TOKEN')).toBe('logged-in');
  expect(fetch.mock.calls[2][1].body.toString()).toBe('username=alice&password=password');
});

it('身份变更取消历史和 SSE，迟到的旧账号响应不能返回新页面', async () => {
  let finish!: (response: Response) => void;
  let signal!: AbortSignal;
  vi.stubGlobal('fetch', vi.fn((_url, options) => { signal = options.signal; return new Promise<Response>(resolve => { finish = resolve; }); }));
  const pending = api.apiJson('/api/conversations');
  api.invalidateIdentity();
  expect(signal.aborted).toBe(true);
  finish(json([{ sessionId: 'alice-private' }]));
  await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
});

it('仅当前身份的 401 触发退出，旧请求的 401 不影响新身份', async () => {
  const changed = vi.fn();
  api.onIdentityInvalidated(changed);
  let finish!: (response: Response) => void;
  vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(resolve => { finish = resolve; })));
  const pending = api.apiJson('/api/conversations');
  api.invalidateIdentity();
  changed.mockClear();
  finish(json({ code: 'AUTHENTICATION_REQUIRED', message: '请登录' }, 401));
  await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
  expect(changed).not.toHaveBeenCalled();
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ code: 'AUTHENTICATION_REQUIRED', message: '请登录' }, 401)));
  await expect(api.apiJson('/api/conversations')).rejects.toMatchObject({ status: 401 });
  expect(changed).toHaveBeenCalledOnce();
});

it('保留已有 token 时不发送空串，版本号随配置提交', async () => {
  const fetch = vi.fn().mockResolvedValueOnce(json({ token: 'csrf', headerName: 'X-CSRF-TOKEN' }))
    .mockResolvedValueOnce(json({ repository: 'owner/repo', tokenConfigured: true, configVersion: 3 }));
  vi.stubGlobal('fetch', fetch);
  await api.saveRepository('owner/repo', '', 2);
  expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({ repository: 'owner/repo', expectedVersion: 2 });
});

it('SSE 返回响应头后仍绑定身份生命周期，且提交聊天携带 CSRF', async () => {
  let signal!: AbortSignal;
  const fetch = vi.fn().mockResolvedValueOnce(json({ token: 'csrf', headerName: 'X-CSRF-TOKEN' }))
    .mockImplementationOnce((_path, options) => { signal = options.signal; return Promise.resolve(new Response('stream', { headers: { 'Content-Type': 'text/event-stream' } })); });
  vi.stubGlobal('fetch', fetch);
  await api.apiFetch('/api/chat/stream', { method: 'POST', body: '{}' });
  expect(new Headers(fetch.mock.calls[1][1].headers).get('X-CSRF-TOKEN')).toBe('csrf');
  expect(signal.aborted).toBe(false);
  api.invalidateIdentity();
  expect(signal.aborted).toBe(true);
});

it('会话过期引发 CSRF_INVALID 时重新确认身份而非反复发送旧令牌', async () => {
  const changed = vi.fn();
  api.onIdentityInvalidated(changed);
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(json({ token: 'expired', headerName: 'X-CSRF-TOKEN' }))
    .mockResolvedValueOnce(json({ code: 'CSRF_INVALID', message: '安全凭据已过期' }, 403))
    .mockResolvedValueOnce(json({ token: 'fresh', headerName: 'X-CSRF-TOKEN' })));
  await expect(api.discardDraft('session')).rejects.toMatchObject({ status: 403 });
  expect(changed).toHaveBeenCalledOnce();
  await expect(api.refreshCsrf()).resolves.toMatchObject({ token: 'fresh' });
});
