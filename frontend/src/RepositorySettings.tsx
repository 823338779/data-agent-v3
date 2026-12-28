import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError, discardDraft, fetchBlockers, fetchRepository, savePlatformToken, saveRepository } from './api';
import type { RepositoryBlocker, RepositoryConfig } from './api';
import type { OdsSourceView } from './odsApi';
import OdsSourceSettings from './OdsSourceSettings';
import { Database, GitBranch, KeyRound, Loader2, RefreshCw } from 'lucide-react';
import { Dialog, DialogClose, DialogTitle } from './components/ui/Dialog';
import { AlertBanner } from './components/ui/AlertBanner';
import { Badge } from './components/ui/Badge';
import { Button } from './components/ui/Button';
import { Input } from './components/ui/Input';

const tabs = [
  { id: 'repository', title: 'Git 仓库', icon: GitBranch, description: '绑定 Git 仓库，用于查看和维护 dbt 模型及指标、维度、数据集等数据资产的定义。' },
  { id: 'platform', title: '指标平台', icon: KeyRound, description: '配置读取资产目录和查询指标所需的个人令牌。' },
  { id: 'ods', title: '上游数据源', icon: Database, description: '配置读取原始业务表的 StarRocks 连接。请使用只读账号，每个连接仅访问一个 schema 的原生表。' },
] as const;

type Tab = typeof tabs[number]['id'];

type Props = {
  initialTab: Tab;
  isMobile: boolean;
  onOdsChanged: (sources: OdsSourceView[]) => void;
  onClose: () => void;
  onOpenConversation: (id: string, title: string) => void;
};

export default function RepositorySettings({ initialTab, isMobile, onClose, onOpenConversation, onOdsChanged }: Props) {
  const [tab, setTab] = useState<Tab>(initialTab);
  const section = tabs.find(item => item.id === tab)!;
  const [feedbackTab, setFeedbackTab] = useState<Tab>('repository');
  const lifetime = useRef<AbortController | null>(null);
  const [config, setConfig] = useState<RepositoryConfig>();
  const [repository, setRepository] = useState('');
  const [token, setToken] = useState('');
  const [platformToken, setPlatformToken] = useState('');
  const [blockers, setBlockers] = useState<RepositoryBlocker[]>([]);
  const [confirmDiscard, setConfirmDiscard] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');

  async function load(signal: AbortSignal) {
    setError('');
    try {
      const [current, pending] = await Promise.all([fetchRepository(signal), fetchBlockers(signal)]);
      setConfig(current);
      setRepository(current.repository ?? '');
      setBlockers(pending);
    } catch (failure) { if (!signal.aborted) setError(failure instanceof Error ? failure.message : '无法读取仓库设置。'); }
  }

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    void load(controller.signal);
    return () => { controller.abort(); };
  }, []);

  async function save(event: FormEvent, setting: 'repository' | 'platform') {
    event.preventDefault();
    if (!config) return;
    const signal = lifetime.current!.signal;
    setFeedbackTab(setting);
    setBusy(true); setError(''); setMessage('');
    try {
      if (setting === 'platform') {
        setConfig(await savePlatformToken(platformToken.trim(), config.configVersion, signal));
        setMessage('指标平台令牌已保存。');
      } else {
        const saved = await saveRepository(repository.trim(), token, config.configVersion, signal);
        setConfig(saved); setRepository(saved.repository ?? '');
        setMessage('仓库设置已保存。实际访问时会检查仓库权限。');
        setBlockers(await fetchBlockers(signal));
      }
    } catch (failure) {
      if (signal.aborted) return;
      if (failure instanceof ApiError && failure.code === 'CONFIG_VERSION_CONFLICT') {
        setPlatformToken(''); setToken('');
        await load(signal);
        setError('设置已在其他页面更新，已加载最新配置。请检查后重新填写并保存。');
      } else {
        setError(failure instanceof Error ? failure.message : '保存失败，请重试。');
        try { setBlockers(await fetchBlockers(signal)); } catch { /* 保留保存失败的业务提示。 */ }
      }
    } finally {
      if (!signal.aborted) {
        if (setting === 'platform') setPlatformToken('');
        else setToken('');
        setBusy(false);
      }
    }
  }

  async function discard(sessionId: string) {
    const signal = lifetime.current!.signal;
    setFeedbackTab('repository');
    setBusy(true); setError(''); setMessage('');
    try {
      await discardDraft(sessionId, signal);
      setConfirmDiscard(undefined);
      setBlockers(await fetchBlockers(signal));
      setMessage('草稿已放弃，可以继续修改仓库设置。');
    } catch (failure) { if (!signal.aborted) setError(failure instanceof Error ? failure.message : '无法放弃草稿。'); }
    finally { if (!signal.aborted) setBusy(false); }
  }

  const tokenRequired = !config?.tokenConfigured || repository.trim() !== config.repository;
  const showFeedback = tab !== 'ods' && (!config || tab === feedbackTab);

  return <Dialog onClose={onClose} className="settings-dialog h-[min(640px,85dvh)] max-w-[780px] md:flex-row">
    <div className="shrink-0 border-b border-zinc-200 bg-zinc-50 p-3 md:w-52 md:border-r md:border-b-0 md:p-4">
      <DialogTitle className="px-2 pt-1 pb-3 text-base font-semibold tracking-tight">账号设置</DialogTitle>
      <div role="tablist" aria-label="设置分类" aria-orientation={isMobile ? 'horizontal' : 'vertical'}
        className="flex gap-1 md:flex-col">
        {tabs.map(({ id, title, icon: Icon }, index) => (
          <button key={id} type="button" role="tab" id={`tab-${id}`} aria-controls={`panel-${id}`}
            aria-selected={tab === id} tabIndex={tab === id ? 0 : -1}
            className="nav-item max-md:w-auto max-md:grow max-md:justify-center max-md:gap-1 max-md:px-1 max-md:text-xs"
            onClick={() => setTab(id)}
            onKeyDown={event => {
              const keys: Record<string, number> = {
                ArrowUp: index - 1, ArrowLeft: index - 1, ArrowDown: index + 1, ArrowRight: index + 1,
                Home: 0, End: tabs.length - 1,
              };
              if (!Object.hasOwn(keys, event.key)) return;
              event.preventDefault();
              const next = tabs[(keys[event.key] + tabs.length) % tabs.length].id;
              setTab(next);
              document.getElementById(`tab-${next}`)?.focus();
            }}>
            <Icon className="max-[375px]:hidden" />{title}
          </button>
        ))}
      </div>
    </div>

    <div className="flex min-h-0 min-w-0 flex-1 flex-col">
      <header className="flex shrink-0 items-start justify-between gap-3 border-b border-zinc-100 px-4 py-4 md:px-6 md:py-5">
        <div>
          <h3 className="text-lg font-semibold tracking-tight">{section.title}</h3>
          <p className="mt-1 text-xs leading-relaxed text-pretty text-zinc-600">{section.description}</p>
        </div>
        <DialogClose label="关闭账号设置" className="max-md:absolute max-md:top-2 max-md:right-3" />
      </header>
      {showFeedback && (message || error || !config) && <div className="max-h-1/3 shrink-0 space-y-2 overflow-y-auto px-4 pt-4 md:px-6">
        {error && <AlertBanner tone="error">{error}</AlertBanner>}
        {message && <AlertBanner tone="success">{message}</AlertBanner>}
        {!config && (error
          ? <Button variant="secondary" onClick={() => void load(lifetime.current!.signal)}><RefreshCw />重新读取设置</Button>
          : <div role="status" className="flex items-center gap-2 text-zinc-600"><Loader2 className="animate-spin" />正在读取仓库设置…</div>)}
      </div>}
      <div hidden={tab !== 'repository'} className="settings-panel" role="tabpanel" id="panel-repository" aria-labelledby="tab-repository">
        {config && <>
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-zinc-200 bg-zinc-50/60 p-4">
            <div className="min-w-0">
              <p className="mb-1 text-xs text-zinc-500">当前仓库</p>
              <strong className="font-semibold wrap-anywhere">{config.repository ?? '尚未配置'}</strong>
            </div>
            <Badge tone={config.tokenConfigured ? 'success' : 'neutral'}>
              令牌{config.tokenConfigured ? '已配置' : '尚未配置'}
            </Badge>
          </div>
          <form className="rounded-xl border border-zinc-200 p-4 sm:p-5" onSubmit={event => void save(event, 'repository')}>
            <label htmlFor="repository">仓库</label>
            <Input id="repository" name="repository" required value={repository} disabled={busy} placeholder="owner/repo"
              onChange={event => { setRepository(event.target.value); setMessage(''); }} aria-describedby="repository-help" />
            <p id="repository-help" className="field-help">填写 owner/repo 或当前 Gitea 实例的仓库地址。更换仓库时需重新填写令牌。</p>
            <label className="mt-4" htmlFor="repository-token">Gitea 访问令牌
              <span className="font-normal text-zinc-500">{tokenRequired ? '（必填）' : '（留空保留原令牌）'}</span>
            </label>
            <Input id="repository-token" name="repository-token" type="password" autoComplete="off" required={tokenRequired}
              value={token} onChange={event => setToken(event.target.value)} disabled={busy} aria-describedby="token-help" />
            <p id="token-help" className="field-help">令牌需包含 write:repository 权限，所属 Gitea 账号也需拥有仓库写权限。保存时不会验证远端权限，令牌不会回显。</p>
            <div className="action-bar">
              <Button type="submit" disabled={busy}>{busy ? '正在处理…' : '保存仓库设置'}</Button>
            </div>
          </form>

          {blockers.length > 0 && <section aria-labelledby="blockers-title">
            <div className="flex items-center justify-between">
              <h4 id="blockers-title" className="font-semibold">需要先处理的会话</h4>
              <Button variant="ghost" size="sm" disabled={busy} onClick={() => {
                setFeedbackTab('repository');
                void fetchBlockers(lifetime.current!.signal).then(setBlockers).catch(failure => {
                  if (!lifetime.current!.signal.aborted) setError(failure.message);
                });
              }}><RefreshCw className="size-3.5" />刷新会话状态</Button>
            </div>
            <p className="field-help">运行结束后才能保存仓库设置。更换仓库前需提交或放弃草稿。提交结果未确认时，请返回会话核对结果。同一仓库可更新 Gitea 令牌并保留草稿。</p>
            <ul className="mt-3 space-y-3">{blockers.map(item => (
              <li key={`${item.sessionId}:${item.status}`} className="rounded-xl border border-zinc-200 p-4">
                <div className="flex items-start justify-between gap-3">
                  <div className="min-w-0 wrap-anywhere">
                    <strong className="font-medium">{item.title}</strong>
                    {item.repository && <p className="field-help">{item.repository}</p>}
                  </div>
                  <Badge tone="warning">{item.status === 'RUNNING' ? '正在运行' : item.status === 'DRAFT' ? '未提交草稿' : '提交结果待确认'}</Badge>
                </div>
                <div className="mt-3 flex flex-wrap justify-end gap-2">
                  <Button variant="secondary" size="sm" disabled={busy} onClick={() => onOpenConversation(item.sessionId, item.title)}>打开会话</Button>
                  {item.status === 'DRAFT' && confirmDiscard !== item.sessionId &&
                    <Button variant="danger" size="sm" disabled={busy} onClick={() => setConfirmDiscard(item.sessionId)}>放弃草稿</Button>}
                </div>
                {item.status === 'DRAFT' && confirmDiscard === item.sessionId &&
                  <AlertBanner tone="warning" className="mt-3">
                    确定放弃“{item.title}”中的未提交修改？此操作无法恢复，不会更改远端仓库。
                    <div className="mt-3 flex flex-wrap justify-end gap-2">
                      <Button variant="secondary" size="sm" disabled={busy} onClick={() => setConfirmDiscard(undefined)}>保留草稿</Button>
                      <Button variant="danger-solid" size="sm" disabled={busy} onClick={() => void discard(item.sessionId)}>确认放弃草稿</Button>
                    </div>
                  </AlertBanner>}
              </li>
            ))}</ul>
          </section>}
        </>}
      </div>
      <div hidden={tab !== 'platform'} className="settings-panel" role="tabpanel" id="panel-platform" aria-labelledby="tab-platform">
        {config && <>
          <div className="flex items-center justify-between gap-2 rounded-xl border border-zinc-200 bg-zinc-50/60 p-4">
            <span className="font-medium">指标平台访问令牌</span>
            <Badge tone={config.platformTokenConfigured ? 'success' : 'neutral'}>{config.platformTokenConfigured ? '已配置' : '尚未配置'}</Badge>
          </div>
          <form className="rounded-xl border border-zinc-200 p-4 sm:p-5" onSubmit={event => void save(event, 'platform')}>
            <label htmlFor="platform-token">指标平台访问令牌</label>
            <Input id="platform-token" type="password" autoComplete="off" required value={platformToken}
              onChange={event => setPlatformToken(event.target.value)} disabled={busy} aria-describedby="platform-token-help" />
            <p id="platform-token-help" className="field-help">填写有权读取资产目录和查询指标的个人平台登录令牌。令牌到期后请重新登录指标平台并更换。</p>
            <div className="action-bar">
              <Button type="submit" disabled={busy}>{busy ? '正在处理…' : '保存平台令牌'}</Button>
            </div>
          </form>
        </>}
      </div>
      <div hidden={tab !== 'ods'} className="min-h-0 flex-1" role="tabpanel" id="panel-ods" aria-labelledby="tab-ods">
        <OdsSourceSettings onChanged={onOdsChanged} />
      </div>
    </div>
  </Dialog>;
}
