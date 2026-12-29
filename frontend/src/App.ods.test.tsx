import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ApiError, apiFetch, apiJson } from './api';
import App from './App';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
  fetchRepository: async () => ({ repository: null, tokenConfigured: false, platformTokenConfigured: false, configVersion: 1 }),
  fetchBlockers: async () => [],
}));

const source = { id: 'store', name: '电商生产', schema: 'ods_shop', scopeVersion: 2, host: 'secret-host', username: 'reader',
  port: 9030, passwordConfigured: true, configVersion: 1 };
const other = { ...source, id: 'second', name: '第二来源', schema: 'ods_second' };
const bound = { dataSourceId: 'store', scopeVersion: 2, name: source.name, schema: source.schema, invalid: false };
const original = '核对订单粒度';
const branchUrl = '/api/account/repository/branches';
const repo = 'org/repo';
let sources: typeof source[] | Promise<typeof source[]>;
let snapshot: Record<string, unknown>;
function open() { render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />); }
function input() { return screen.getByRole('textbox') as HTMLTextAreaElement; }
function type() { fireEvent.change(input(), { target: { value: original } }); }
function send() { fireEvent.click(screen.getByRole('button', { name: '发送消息' })); }
function body() { return JSON.parse(String(vi.mocked(apiFetch).mock.calls[0][1]!.body)); }
function defaultSourceButton() { return screen.findByRole('button', { name: '电商生产 / ods_shop' }); }

beforeEach(() => {
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  sources = [source];
  snapshot = { title: '原会话', messages: [{ id: 'm', role: 'user', content: '订单需求' }] };
  vi.mocked(apiJson).mockImplementation(async (path, options) => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return [{ sessionId: 'old', title: '原会话' }];
    if (path === '/api/account/ods-data-sources') return sources;
    if (path === '/api/account/ods-data-sources/second') return other;
    if (path === branchUrl + '?page=1') return { repository: repo, data: { branches: ['main'], nextPage: 2 } };
    if (path === branchUrl + '?page=2') return { repository: repo, data: { branches: ['dev/demo'] } };
    if (path === branchUrl && options?.method === 'POST') {
      const { repositoryName, branchName } = JSON.parse(String(options.body));
      if (branchName === 'main') throw new ApiError(409, 'BRANCH_EXISTS', '分支已存在');
      return { repositoryName, branchName };
    }
    if (snapshot.notFound) throw new ApiError(404, 'NOT_FOUND', '未找到');
    return { id: path.split('/').at(-1), ...snapshot };
  });
  vi.mocked(apiFetch).mockImplementation(async (_path, init) => {
    const { sessionId, odsSelection, gitBranch } = JSON.parse(String(init!.body));
    if (odsSelection) snapshot.odsBinding = bound;
    if (gitBranch) snapshot.gitBranch = gitBranch;
    const event = { sessionId, iteration: 1, type: 'COMPLETED', text: null, tool: null, status: 'COMPLETED' };
    return new Response('event: COMPLETED\ndata: ' + JSON.stringify(event) + '\n\n',
      { headers: { 'Content-Type': 'text/event-stream' } });
  });
});
afterEach(() => {
  cleanup(); window.history.replaceState(null, '', '/'); vi.unstubAllGlobals(); vi.resetAllMocks();
});

it('defaults to main, allows switching before first message, and locks after sending', async () => {
  open(); await defaultSourceButton();
  const picker = screen.getByRole('button', { name: 'main' }) as HTMLButtonElement;
  expect(picker.disabled).toBe(false);
  fireEvent.click(picker);
  fireEvent.click(await screen.findByRole('button', { name: 'dev/demo' }));
  // 发送第一条消息前仍可切换分支
  const chosen = screen.getByRole('button', { name: 'dev/demo' }) as HTMLButtonElement;
  expect(chosen.disabled).toBe(false);
  const nav = within(screen.getByRole('navigation', { name: '历史会话' }));
  expect(nav.queryByText('dev/demo')).toBeNull();
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().gitBranch).toEqual({ repositoryName: repo, branchName: 'dev/demo' });
  expect(body().odsSelection).toEqual({ dataSourceId: source.id, scopeVersion: 2 });
  expect(body().message).toBe(original);
  expect((screen.getByRole('button', { name: 'dev/demo' }) as HTMLButtonElement).disabled).toBe(true);
  expect(await nav.findByRole('list', { name: 'org/repo / dev/demo' })).toBeTruthy();
});

it('locks the previously chosen branch after reload and resets new conversations to main', async () => {
  window.history.replaceState(null, '', '/chat/old');
  snapshot.gitBranch = { repositoryName: repo, branchName: 'dev/demo' };
  open();
  const current = await screen.findByRole('button', { name: 'dev/demo' });
  expect((current as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(current);
  expect(screen.queryByText('新建分支')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '新建对话' }));
  expect((screen.getByRole('button', { name: 'main' }) as HTMLButtonElement).disabled).toBe(false);
});

it('creates from the selected base, keeps a duplicate error editable, and stays editable until first send', async () => {
  open();
  await screen.findByText('原会话');
  type();
  fireEvent.click(screen.getByRole('button', { name: 'main' }));
  fireEvent.click(await screen.findByRole('button', { name: '新建分支' }));
  const base = screen.getByLabelText('基准分支') as HTMLSelectElement;
  expect(base.value).toBe('');
  fireEvent.change(base, { target: { value: 'dev/demo' } });
  const name = screen.getByLabelText('新分支名称');
  fireEvent.change(name, { target: { value: 'main' } });
  fireEvent.click(screen.getByRole('button', { name: '创建并选择' }));
  await screen.findByText('分支已存在');
  fireEvent.change(name, { target: { value: 'feat/orders' } });
  fireEvent.click(screen.getByRole('button', { name: '创建并选择' }));
  expect((await screen.findByRole('button', { name: 'feat/orders' }) as HTMLButtonElement).disabled).toBe(false);
  expect(apiFetch).not.toHaveBeenCalled();
  const post = vi.mocked(apiJson).mock.calls.filter(([path]) => path === branchUrl);
  expect(post).toHaveLength(2);
  expect(JSON.parse(String(post[1][1]?.body))).toEqual({
    repositoryName: repo, baseBranch: 'dev/demo', branchName: 'feat/orders',
  });
  expect(input().value).toBe(original);
  send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().gitBranch).toEqual({ repositoryName: repo, branchName: 'feat/orders' });
  expect((screen.getByRole('button', { name: 'feat/orders' }) as HTMLButtonElement).disabled).toBe(true);
});

it('keeps the default source cleared when the picker reopens', async () => {
  open();
  fireEvent.click(await defaultSourceButton());
  await screen.findByRole('button', { name: '电商生产 / ods_shop', pressed: true });
  expect(screen.getByText(/原始业务表/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '取消选择' }));
  fireEvent.click(screen.getByText('未选择上游数据源'));
  await screen.findByRole('button', { name: '电商生产 / ods_shop', pressed: false });
  fireEvent.keyDown(screen.getByText('未选择上游数据源'), { key: 'Escape' });
  expect(screen.queryByText('电商生产 / ods_shop')).toBeNull();
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().odsSelection).toBeUndefined();
});

it('selects the first source without opening the picker and sends it only once', async () => {
  sources = [source, other];
  open(); await defaultSourceButton();
  expect(document.body.textContent).not.toContain('secret-host');
  expect(document.body.textContent).toContain('当前模型');
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().odsSelection).toEqual({ dataSourceId: source.id, scopeVersion: 2 });
  await screen.findByText('订单需求');
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(2));
  expect(JSON.parse(String(vi.mocked(apiFetch).mock.calls[1][1]?.body)).odsSelection).toBeUndefined();
});

it('defaults to the first source again in a new conversation after clearing it', async () => {
  open();
  fireEvent.click(await defaultSourceButton());
  fireEvent.click(screen.getByRole('button', { name: '取消选择' }));
  fireEvent.click(screen.getByRole('button', { name: '新建对话' }));
  await defaultSourceButton();
});

it('lets a manual selection override the first source', async () => {
  sources = [other, source];
  open();
  fireEvent.click(await screen.findByRole('button', { name: '第二来源 / ods_second' }));
  fireEvent.click(await screen.findByRole('button', { name: '电商生产 / ods_shop', pressed: false }));
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().odsSelection).toEqual({ dataSourceId: source.id, scopeVersion: 2 });
});

it('waits for the default before sending and allows ordinary chat with no sources', async () => {
  let resolveSources!: (items: typeof source[]) => void;
  sources = new Promise(resolve => { resolveSources = resolve; });
  open(); await screen.findByText('原会话');
  type();
  const submit = screen.getByRole('button', { name: '发送消息' });
  expect(submit).toHaveProperty('disabled', true);
  resolveSources([]);
  await waitFor(() => expect(submit).toHaveProperty('disabled', false));
  send();
  expect(body().odsSelection).toBeUndefined();
});

it('keepsDraftOnBindingConflict', async () => {
  open(); await defaultSourceButton(); type();
  snapshot.odsBinding = { ...bound, name: '另一页面', dataSourceId: 'changed' };
  vi.mocked(apiFetch).mockRejectedValueOnce(new ApiError(409, 'ODS_BINDING_CONFLICT', '来源已变化'));
  send();
  await screen.findByText(/另一页面 \/ ods_shop/);
  expect(apiFetch).toHaveBeenCalledOnce();
  expect(input().value).toBe(original);
  expect(screen.queryByText(original, { selector: 'p' })).toBeNull();
});

it('recoversAnUnacceptedFirstRequest', async () => {
  open(); await defaultSourceButton(); type();
  snapshot.notFound = true;
  vi.mocked(apiFetch).mockRejectedValueOnce(new ApiError(409, 'ODS_BINDING_CONFLICT', '来源已变化'));
  send();
  await waitFor(() => expect(input().value).toBe(original));
  expect(screen.getByText('未选择上游数据源')).toBeTruthy();
  await waitFor(() => expect((screen.getByRole('button', { name: '发送消息' }) as HTMLButtonElement).disabled).toBe(false));
});

it('restoresBoundSessionBeforeSending', async () => {
  window.history.replaceState(null, '', '/chat/old');
  snapshot.odsBinding = bound;
  open();
  const picker = await screen.findByRole('button', { name: /电商生产 \/ ods_shop/ });
  expect(picker.textContent).toContain('电商生产 / ods_shop');
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().odsSelection).toBeUndefined();
});

it('switchDoesNotMoveDraft', async () => {
  window.history.replaceState(null, '', '/chat/old');
  sources = [source, other]; snapshot.odsBinding = bound;
  open(); await screen.findByText('订单需求'); type();
  fireEvent.click(screen.getByRole('button', { name: /电商生产 \/ ods_shop/ }));
  fireEvent.click(await screen.findByText('第二来源 / ods_second'));
  fireEvent.click(screen.getByText('用此数据源新建会话'));
  expect(window.location.pathname).not.toBe('/chat/old');
  expect(screen.getByRole('button', { name: '第二来源 / ods_second' })).toBeTruthy();
  expect(input().value).toBe('');
  fireEvent.click(screen.getByRole('button', { name: '原会话' }));
  expect(input().value).toBe(original);
});

it('locksThePickerWhileAnswering', async () => {
  window.history.replaceState(null, '', '/chat/old');
  snapshot.pendingQuestion = { toolCallId: 'q', question: '口径', options: [] };
  snapshot.odsBinding = { invalid: true };
  open(); await screen.findByText('订单需求');
  const picker = screen.getByRole('button', { name: /上游数据源已变更或删除/ }) as HTMLButtonElement;
  expect(picker.disabled).toBe(true);
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().feedback).toEqual({ toolCallId: 'q' });
  expect(body().odsSelection).toBeUndefined();
});

it('refreshesTheSourceWhenAnotherTabBindsTheConversation', async () => {
  window.history.replaceState(null, '', '/chat/old');
  open(); await screen.findByText('订单需求'); type();
  snapshot.odsBinding = bound;
  fireEvent.focus(window);
  await screen.findByRole('button', { name: /电商生产 \/ ods_shop/ });
  expect(input().value).toBe(original);
  expect(apiFetch).not.toHaveBeenCalled();
});

it('observesServerBindingOnARequestWithNoManualChoice', async () => {
  window.history.replaceState(null, '', '/chat/old');
  open(); await screen.findByText('订单需求');
  snapshot.odsBinding = bound;
  type(); send();
  await screen.findByRole('button', { name: /电商生产 \/ ods_shop/ });
  expect(body().odsSelection).toBeUndefined();
  expect(apiFetch).toHaveBeenCalledOnce();
});

it('opens source settings from the picker and returns focus on Escape', async () => {
  open();
  const picker = await defaultSourceButton();
  fireEvent.click(picker);
  fireEvent.click(await screen.findByRole('button', { name: '去账号设置' }));
  const dialog = await screen.findByRole('dialog', { name: '账号设置' });
  expect(screen.getByRole('tab', { name: '上游数据源', selected: true })).toBe(document.activeElement);
  expect(screen.getByRole('tabpanel', { name: '上游数据源' })).toBeTruthy();
  fireEvent.keyDown(dialog, { key: 'Escape' });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  await waitFor(() => expect(document.activeElement).toBe(picker));
});

it('keeps unsaved settings while navigating tabs by keyboard', async () => {
  open();
  fireEvent.click(await screen.findByRole('button', { name: '账号设置' }));
  const repository = await screen.findByRole('textbox', { name: '仓库' });
  fireEvent.change(repository, { target: { value: 'team/metrics' } });
  fireEvent.keyDown(screen.getByRole('tab', { name: 'Git 仓库' }), { key: 'ArrowDown' });
  const platform = screen.getByRole('tab', { name: '指标平台', selected: true });
  expect(document.activeElement).toBe(platform);
  expect(screen.queryByRole('button', { name: '保存仓库设置' })).toBeNull();
  expect(screen.getByRole('button', { name: '保存平台令牌' })).toBeTruthy();
  fireEvent.keyDown(platform, { key: 'End' });
  fireEvent.click(await screen.findByRole('button', { name: '添加数据源' }));
  fireEvent.change(screen.getByLabelText('名称'), { target: { value: '测试库' } });
  fireEvent.keyDown(screen.getByRole('tab', { name: '上游数据源' }), { key: 'Home' });
  expect(screen.getByRole('textbox', { name: '仓库' })).toHaveProperty('value', 'team/metrics');
  fireEvent.click(screen.getByRole('tab', { name: '上游数据源' }));
  expect(screen.getByRole('textbox', { name: '名称' })).toHaveProperty('value', '测试库');
});

it.each([false, true])('preserves the source choice after editing another source (cleared: %s)', async cleared => {
  sources = [source, other];
  open(); await defaultSourceButton(); type();
  if (cleared) {
    fireEvent.click(screen.getByRole('button', { name: '电商生产 / ods_shop' }));
    fireEvent.click(screen.getByRole('button', { name: '取消选择' }));
  }
  fireEvent.click(screen.getByRole('button', { name: '账号设置' }));
  expect(screen.getByRole('tab', { name: 'Git 仓库', selected: true })).toBeTruthy();
  fireEvent.click(screen.getByRole('tab', { name: '上游数据源' }));
  const actions = await screen.findAllByText('编辑');
  fireEvent.click(actions[1]);
  fireEvent.change(screen.getByLabelText('名称'), { target: { value: '新名称' } });
  fireEvent.click(screen.getByText('保存数据源'));
  await screen.findByText('数据源已保存。');
  fireEvent.click(screen.getByRole('button', { name: '关闭账号设置' }));
  expect(input().value).toBe(original);
  expect(screen.getByRole('button', { name: cleared ? '未选择上游数据源' : '电商生产 / ods_shop' })).toBeTruthy();
});
