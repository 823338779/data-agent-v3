import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError, discardDraft, fetchBlockers, fetchRepository, savePlatformToken, saveRepository } from './api';
import type { RepositoryBlocker, RepositoryConfig } from './api';
import type { OdsSourceView } from './odsApi';
import OdsSourceSettings from './OdsSourceSettings';
import { Icon } from './Icons';

export default function RepositorySettings({ onClose, onOpenConversation, onOdsChanged }: { onOdsChanged?: (sources: OdsSourceView[]) => void; onClose: () => void; onOpenConversation: (id: string, title: string) => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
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
    dialog.current?.showModal();
    void load(controller.signal);
    return () => { controller.abort(); };
  }, []);

  async function save(event: FormEvent, setting: 'repository' | 'platform') {
    event.preventDefault();
    if (!config) return;
    const signal = lifetime.current!.signal;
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
  return <dialog ref={dialog} className="repository-dialog" aria-labelledby="repository-title" onCancel={event => { event.preventDefault(); onClose(); }}>
    <header className="settings-heading"><h2 id="repository-title">账号设置</h2><button className="icon-button" type="button" aria-label="关闭账号设置" onClick={onClose}><Icon name="close" /></button></header>
    <p className="account-help">绑定用于 Git 工具的仓库。未配置仓库时，仍可普通聊天。</p>
    {config ? <>
      <p className="repository-current">当前仓库：<strong>{config.repository ?? '尚未配置'}</strong><br />访问令牌：{config.tokenConfigured ? '已配置（不会回显）' : '尚未配置'}</p>
      <form className="account-form" onSubmit={event => void save(event, 'repository')}>
        <label htmlFor="repository">仓库</label>
        <input id="repository" name="repository" required value={repository} onChange={event => { setRepository(event.target.value); setMessage(''); }} placeholder="owner/repo" disabled={busy} aria-describedby="repository-help" />
        <p id="repository-help" className="field-help">填写 owner/repo 或当前 Gitea 实例的仓库地址。更换仓库时需重新填写令牌。</p>
        <label htmlFor="repository-token">Gitea 访问令牌{tokenRequired ? '（必填）' : '（留空保留原令牌）'}</label>
        <input id="repository-token" name="repository-token" type="password" autoComplete="off" required={tokenRequired} value={token} onChange={event => setToken(event.target.value)} disabled={busy} aria-describedby="token-help" />
        <p id="token-help" className="field-help">令牌需包含 write:repository 权限，所属 Gitea 账号也需拥有仓库写权限。保存设置不会验证远端权限。</p>
        <button className="primary-button" type="submit" disabled={busy}>{busy ? '正在处理…' : '保存仓库设置'}</button>
      </form>
      <form className="account-form" onSubmit={event => void save(event, 'platform')}>
        <label htmlFor="platform-token">指标平台访问令牌（{config.platformTokenConfigured ? '已配置，可更换' : '尚未配置'}）</label>
        <input id="platform-token" type="password" autoComplete="off" required value={platformToken} onChange={event => setPlatformToken(event.target.value)} disabled={busy} aria-describedby="platform-token-help" />
        <p id="platform-token-help" className="field-help">填写有权读取资产目录和查询指标的个人平台登录令牌。令牌到期后请重新登录指标平台并更换。</p>
        <button className="primary-button" type="submit" disabled={busy}>保存平台令牌</button>
      </form>
    </> : !error ? <p role="status">正在读取仓库设置…</p> : <button className="text-button" onClick={() => void load(lifetime.current!.signal)}>重新读取设置</button>}
    {error ? <p className="account-error" role="alert">{error}</p> : null}
    {message ? <p className="account-message" role="status">{message}</p> : null}
    {blockers.length ? <section className="repository-blockers" aria-labelledby="blockers-title">
      <h3 id="blockers-title">需要先处理的会话</h3>
      <p className="field-help">运行结束后才能保存仓库设置。更换仓库前需提交或放弃草稿；提交结果未确认时，请返回会话核对结果。同一仓库可更新 Gitea 令牌并保留草稿。</p>
      <ul>{blockers.map(item => <li key={`${item.sessionId}:${item.status}`}>
        <div><strong>{item.title}</strong><span>{item.status === 'RUNNING' ? '正在运行' : item.status === 'DRAFT' ? '未提交草稿' : '提交结果待确认'}</span></div>
        {item.repository ? <p>{item.repository}</p> : null}
        <div className="blocker-actions"><button className="text-button" type="button" disabled={busy} onClick={() => onOpenConversation(item.sessionId, item.title)}>返回会话</button>
          {item.status === 'DRAFT' && confirmDiscard !== item.sessionId ? <button className="text-button danger-button" type="button" disabled={busy} onClick={() => setConfirmDiscard(item.sessionId)}>放弃草稿…</button> : null}</div>
        {item.status === 'DRAFT' && confirmDiscard === item.sessionId ? <div className="discard-confirmation"><p>确定放弃“{item.title}”中的未提交修改？此操作无法恢复，不会更改远端仓库。</p><button className="text-button danger-button" disabled={busy} onClick={() => void discard(item.sessionId)}>确认放弃草稿</button><button className="text-button" disabled={busy} onClick={() => setConfirmDiscard(undefined)}>保留草稿</button></div> : null}
      </li>)}</ul>
      <button className="text-button" disabled={busy} onClick={() => { void fetchBlockers(lifetime.current!.signal).then(setBlockers).catch(failure => { if (!lifetime.current!.signal.aborted) setError(failure.message); }); }}>刷新会话状态</button>
    </section> : null}
    <OdsSourceSettings onChanged={onOdsChanged ?? (() => {})} />
  </dialog>;
}
