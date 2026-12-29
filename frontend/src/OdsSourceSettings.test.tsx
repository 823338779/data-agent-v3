import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import OdsSourceSettings from './OdsSourceSettings';
import { invalidateIdentity } from './api';

const source = { id: 'a', name: '订单', schema: 'ods_a', host: 'warehouse', port: 9030, username: 'reader',
  configVersion: 4, scopeVersion: 2, passwordConfigured: true };
const base = '/api/account/ods-data-sources';
const calls: { path: string; method: string; body?: Record<string, unknown> }[] = [];
const changed = vi.fn();
let conflict = false;

beforeEach(() => {
  calls.length = 0;
  changed.mockClear();
  conflict = false;
  vi.stubGlobal('fetch', vi.fn(async (path: string, init: RequestInit) => {
    if (path === '/api/auth/csrf') return Response.json({ headerName: 'X-CSRF', token: 'token' });
    const method = init.method ?? 'GET';
    calls.push({ path, method, body: init.body ? JSON.parse(String(init.body)) : undefined });
    if (method === 'GET') return Response.json([source]);
    expect(new Headers(init.headers).get('X-CSRF')).toBe('token');
    if (conflict) return Response.json({ code: 'ODS_VERSION_CONFLICT', message: '配置已更新' }, { status: 409 });
    if (method === 'DELETE') return new Response(null, { status: 204 });
    return Response.json(path.endsWith('/test') ? { visibleTableCount: 0 } : source);
  }));
});
afterEach(() => { cleanup(); invalidateIdentity(); vi.unstubAllGlobals(); });

async function edit() {
  render(<OdsSourceSettings onChanged={changed} />);
  fireEvent.click(await screen.findByText('编辑'));
  return screen.getByLabelText('密码') as HTMLInputElement;
}

it('testsUnsavedValuesWithoutSaving', async () => {
  const password = await edit();
  fireEvent.change(screen.getByLabelText('端口'), { target: { value: '9031' } });
  fireEvent.change(password, { target: { value: 'new password' } });
  fireEvent.click(screen.getByText('测试连接'));
  await screen.findByText(/没有可见的表或视图/);
  expect(calls.at(-1)).toMatchObject({ path: base + '/test', method: 'POST',
    body: { id: 'a', expectedVersion: 4, password: 'new password', port: 9031 } });
  expect(calls.filter(call => call.method === 'PUT')).toHaveLength(0);
  expect(changed).not.toHaveBeenCalled();
});

it.each(['', 'test-password'])('testsAndSavesTheSameConnectionFields with password "%s"', async password => {
  render(<OdsSourceSettings onChanged={changed} />);
  fireEvent.click(await screen.findByText('添加数据源'));
  for (const [label, value] of [['名称', '订单库'], ['主机', 'shop.example'], ['Schema', 'ods_shop'],
    ['数据库用户名', 'reader'], ['密码', password]]) {
    fireEvent.change(screen.getByLabelText(label), { target: { value } });
  }
  expect((screen.getByLabelText('密码') as HTMLInputElement).required).toBe(false);
  fireEvent.click(screen.getByText('测试连接'));
  await screen.findByText(/没有可见的表或视图/);
  fireEvent.click(screen.getByText('保存数据源'));
  await screen.findByText('数据源已保存。');
  const body = { name: '订单库', host: 'shop.example', port: 9030, schema: 'ods_shop', username: 'reader', password };
  expect(calls.filter(call => call.method === 'POST')).toEqual([
    { path: base + '/test', method: 'POST', body },
    { path: base, method: 'POST', body },
  ]);
});

it('testsAndSavesAnExplicitEmptyPasswordWhenEditing', async () => {
  const password = await edit();
  fireEvent.change(password, { target: { value: 'do-not-send' } });
  fireEvent.click(screen.getByLabelText('使用空密码'));
  expect(password.disabled).toBe(true);
  expect(password.value).toBe('');
  fireEvent.click(screen.getByText('测试连接'));
  await screen.findByText(/没有可见的表或视图/);
  fireEvent.click(screen.getByText('保存数据源'));
  await screen.findByText('数据源已保存。');
  expect(calls[1]).toMatchObject({ path: base + '/test', body: { password: '', useEmptyPassword: true } });
  expect(calls[2]).toMatchObject({ path: base + '/a', body: { password: '', useEmptyPassword: true } });
});

it('offersToClearTheSavedPasswordOnlyForTheSameTarget', async () => {
  const password = await edit();
  expect(password.value).toBe('');
  expect(password.placeholder).toBe('留空保留原密码');
  fireEvent.click(screen.getByLabelText('使用空密码'));
  fireEvent.change(screen.getByLabelText('主机'), { target: { value: 'changed' } });
  expect(screen.queryByLabelText('使用空密码')).toBeNull();
  expect(password.disabled).toBe(false);
  expect(password.placeholder).toBe('可留空');
});

it('showsNoEchoAfterConflict', async () => {
  const password = await edit();
  conflict = true;
  fireEvent.change(password, { target: { value: 'never-echo' } });
  fireEvent.click(screen.getByText('保存数据源'));
  await waitFor(() => expect(calls.filter(call => call.method === 'GET')).toHaveLength(2));
  expect(calls[1].path).toBe(base + '/a');
  expect(calls[1].body).not.toHaveProperty('id');
  expect((screen.getByLabelText('密码') as HTMLInputElement).value).toBe('');
});

it('confirmsDeletionAndNotifiesOnlyAfterMutation', async () => {
  render(<OdsSourceSettings onChanged={changed} />);
  fireEvent.click(await screen.findByText('删除'));
  fireEvent.click(screen.getByText('取消'));
  expect(calls).toHaveLength(1);
  fireEvent.click(screen.getByText('删除'));
  fireEvent.click(screen.getByText('确认删除'));
  await waitFor(() => expect(changed).toHaveBeenCalledOnce());
  expect(calls[1]).toMatchObject({ path: base + '/a?expectedVersion=4', method: 'DELETE' });
});

it('ignoresLateSaveAfterAccountChange', async () => {
  await edit();
  fireEvent.click(screen.getByText('保存数据源'));
  invalidateIdentity();
  cleanup();
  await new Promise(resolve => setTimeout(resolve, 0));
  expect(changed).not.toHaveBeenCalled();
});

it.each([['主机', 'other'], ['端口', '9031'], ['数据库用户名', 'new_reader']])(
  'clearsTypedPasswordBeforeTargetChange %s', async (label, value) => {
    const password = await edit();
    fireEvent.change(password, { target: { value: 'only-for-first-host' } });
    fireEvent.change(screen.getByLabelText(label), { target: { value } });
    expect(password.value).toBe('');
    expect(password.required).toBe(false);
    fireEvent.click(screen.getByText('测试连接'));
    await screen.findByText(/没有可见的表或视图/);
    fireEvent.click(screen.getByText('保存数据源'));
    await screen.findByText('数据源已保存。');
    expect(calls[1]).toMatchObject({ path: base + '/test', body: { password: '' } });
    expect(calls[2]).toMatchObject({ path: base + '/a', method: 'PUT', body: { password: '' } });
  });
