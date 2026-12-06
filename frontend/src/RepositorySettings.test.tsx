// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import RepositorySettings from './RepositorySettings';
import { ApiError, discardDraft, fetchBlockers, fetchRepository, savePlatformToken, saveRepository } from './api';

vi.mock('./api', async importOriginal => ({ ...await importOriginal<typeof import('./api')>(), discardDraft: vi.fn(), fetchBlockers: vi.fn(), fetchRepository: vi.fn(), saveRepository: vi.fn(), savePlatformToken: vi.fn() }));
let container: HTMLDivElement;
let root: ReturnType<typeof createRoot>;
const config = { repository: 'team/metrics', tokenConfigured: true, platformTokenConfigured: false, configVersion: 2, updatedAt: '2026-12-05' };

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  HTMLDialogElement.prototype.showModal = vi.fn();
  vi.mocked(fetchRepository).mockResolvedValue(config);
  vi.mocked(fetchBlockers).mockResolvedValue([{ sessionId: 'draft', title: '待编辑指标', repository: 'team/metrics', status: 'DRAFT' }, { sessionId: 'pending', title: '核对提交', repository: 'team/metrics', status: 'SUBMITTING' }]);
  vi.mocked(discardDraft).mockResolvedValue(new Response(null, { status: 204 }));
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); vi.clearAllMocks(); vi.unstubAllGlobals(); });
const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label)!;

it('账号可以单独保存平台令牌，成功后只显示配置状态', async () => {
  vi.mocked(fetchRepository).mockResolvedValue({ ...config, repository: null, tokenConfigured: false });
  vi.mocked(savePlatformToken).mockResolvedValue({ ...config, repository: null, tokenConfigured: false, platformTokenConfigured: true, configVersion: 3 });
  await act(async () => root.render(<RepositorySettings onClose={vi.fn()} onOpenConversation={vi.fn()} />));
  const field = container.querySelector<HTMLInputElement>('#platform-token')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, 'personal-token');
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await act(async () => button('保存平台令牌').click());
  expect(savePlatformToken).toHaveBeenCalledWith('personal-token', 2, expect.any(AbortSignal));
  expect(saveRepository).not.toHaveBeenCalled();
  expect(field.value).toBe('');
  expect(container.textContent).toContain('已配置，可更换');
});

it('不回显 token，放弃草稿需明确确认，SUBMITTING 无删除入口', async () => {
  await act(async () => root.render(<RepositorySettings onClose={vi.fn()} onOpenConversation={vi.fn()} />));
  expect(container.querySelector<HTMLInputElement>('#repository-token')!.value).toBe('');
  expect(container.querySelectorAll('.danger-button')).toHaveLength(1);
  await act(async () => button('放弃草稿…').click());
  expect(discardDraft).not.toHaveBeenCalled();
  await act(async () => button('确认放弃草稿').click());
  expect(discardDraft).toHaveBeenCalledWith('draft', expect.any(AbortSignal));
});

it('配置版本冲突加载新配置并要求用户检查后重新提交', async () => {
  await act(async () => root.render(<RepositorySettings onClose={vi.fn()} onOpenConversation={vi.fn()} />));
  vi.mocked(saveRepository).mockRejectedValue(new ApiError(409, 'CONFIG_VERSION_CONFLICT', '配置已更新'));
  vi.mocked(fetchRepository).mockResolvedValue({ ...config, repository: 'team/new', configVersion: 3 });
  await act(async () => container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })));
  expect(container.querySelector<HTMLInputElement>('#repository')!.value).toBe('team/new');
  expect(container.textContent).toContain('请检查后重新填写并保存');
  expect(saveRepository).toHaveBeenCalledOnce();
});
