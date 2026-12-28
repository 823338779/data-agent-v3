import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ApiError, apiFetch, apiJson } from './api';
import App from './App';

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), apiJson: vi.fn(), apiFetch: vi.fn(),
}));

const source = { id: 'store', name: '电商生产', schema: 'ods_shop', scopeVersion: 2, host: 'secret-host', username: 'reader',
  port: 9030, passwordConfigured: true, configVersion: 1 };
const other = { ...source, id: 'second', name: '第二来源', schema: 'ods_second' };
const bound = { dataSourceId: 'store', scopeVersion: 2, name: source.name, schema: source.schema, invalid: false };
const original = '核对订单粒度';
let sources = [source];
let snapshot: Record<string, unknown>;
function open() { render(<App account={{ userId: 'u', username: '用户' }} onLogout={vi.fn()} />); }
function input() { return screen.getByRole('textbox') as HTMLTextAreaElement; }
function type() { fireEvent.change(input(), { target: { value: original } }); }
function send() { fireEvent.click(screen.getByRole('button', { name: '发送消息' })); }
function body() { return JSON.parse(String(vi.mocked(apiFetch).mock.calls[0][1]!.body)); }
async function choose() {
  fireEvent.click(await screen.findByText('未选择 ODS'));
  fireEvent.click(await screen.findByText('电商生产 / ods_shop'));
}

beforeEach(() => {
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }));
  sources = [source];
  snapshot = { title: '原会话', messages: [{ id: 'm', role: 'user', content: '订单需求' }] };
  vi.mocked(apiJson).mockImplementation(async path => {
    if (path === '/api/config') return { configured: true, model: 'test', missing: [] };
    if (path === '/api/conversations') return [{ sessionId: 'old', title: '原会话' }];
    if (path === '/api/account/ods-data-sources') return sources;
    if (path === '/api/account/repository') return { repository: null, configVersion: 1 };
    if (path === '/api/account/repository/blockers') return [];
    if (path === '/api/account/ods-data-sources/second') return other;
    if (snapshot.notFound) throw new ApiError(404, 'NOT_FOUND', '未找到');
    return { id: path.split('/').at(-1), ...snapshot };
  });
  vi.mocked(apiFetch).mockImplementation(async (_path, init) => {
    const { sessionId, odsSelection } = JSON.parse(String(init!.body));
    if (odsSelection) snapshot.odsBinding = bound;
    const event = { sessionId, iteration: 1, type: 'COMPLETED', text: null, tool: null, status: 'COMPLETED' };
    return new Response('event: COMPLETED\ndata: ' + JSON.stringify(event) + '\n\n',
      { headers: { 'Content-Type': 'text/event-stream' } });
  });
});
afterEach(() => {
  cleanup(); window.history.replaceState(null, '', '/'); vi.unstubAllGlobals(); vi.resetAllMocks();
});

it('neverAutoSelectsOnlySource', async () => {
  open();
  await screen.findByText('原会话');
  fireEvent.click(screen.getByText('未选择 ODS'));
  await screen.findByText('电商生产 / ods_shop');
  fireEvent.keyDown(screen.getByText('未选择 ODS'), { key: 'Escape' });
  expect(screen.queryByText('电商生产 / ods_shop')).toBeNull();
  type(); send();
  await waitFor(() => expect(apiFetch).toHaveBeenCalledOnce());
  expect(body().odsSelection).toBeUndefined();
});

it('sendsOnlyManualChoice', async () => {
  open(); await choose();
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

it('keepsDraftOnBindingConflict', async () => {
  open(); await choose(); type();
  snapshot.odsBinding = { ...bound, name: '另一页面', dataSourceId: 'changed' };
  vi.mocked(apiFetch).mockRejectedValueOnce(new ApiError(409, 'ODS_BINDING_CONFLICT', '来源已变化'));
  send();
  await screen.findByText(/另一页面 \/ ods_shop/);
  expect(apiFetch).toHaveBeenCalledOnce();
  expect(input().value).toBe(original);
  expect(screen.queryByText(original, { selector: 'p' })).toBeNull();
});

it('recoversAnUnacceptedFirstRequest', async () => {
  open(); await choose(); type();
  snapshot.notFound = true;
  vi.mocked(apiFetch).mockRejectedValueOnce(new ApiError(409, 'ODS_BINDING_CONFLICT', '来源已变化'));
  send();
  await waitFor(() => expect(input().value).toBe(original));
  expect(screen.getByText('未选择 ODS')).toBeTruthy();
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
  expect(input().value).toBe('');
  fireEvent.click(screen.getByRole('button', { name: '原会话' }));
  expect(input().value).toBe(original);
});

it('locksThePickerWhileAnswering', async () => {
  window.history.replaceState(null, '', '/chat/old');
  snapshot.pendingQuestion = { toolCallId: 'q', question: '口径', options: [] };
  snapshot.odsBinding = { invalid: true };
  open(); await screen.findByText('订单需求');
  const picker = screen.getByRole('button', { name: /原数据源已变更或删除/ }) as HTMLButtonElement;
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

it('retainsPendingSelectionWhenEditingAnotherSource', async () => {
  sources = [source, other];
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {
    configurable: true, value() { this.setAttribute('open', ''); },
  });
  open(); await choose(); type();
  fireEvent.click(screen.getByRole('button', { name: '账号设置' }));
  const actions = await screen.findAllByText('编辑');
  fireEvent.click(actions[1]);
  fireEvent.change(screen.getByLabelText('名称'), { target: { value: '新名称' } });
  fireEvent.click(screen.getByText('保存数据源'));
  await screen.findByText('数据源已保存。');
  fireEvent.click(screen.getByRole('button', { name: '关闭账号设置' }));
  expect(input().value).toBe(original);
  expect(screen.getByRole('button', { name: /电商生产 \/ ods_shop/ })).toBeTruthy();
  Reflect.deleteProperty(HTMLDialogElement.prototype, 'showModal');
});
