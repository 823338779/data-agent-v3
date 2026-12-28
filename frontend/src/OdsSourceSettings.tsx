import { useEffect, useRef, useState } from 'react';
import { ApiError } from './api';
import { deleteOdsSource, listOdsSources, saveOdsSource, testOdsSource } from './odsApi';
import type { OdsSourceInput, OdsSourceView } from './odsApi';

function fields(source?: OdsSourceView): OdsSourceInput {
  if (!source) return { name: '', host: '', port: 9030, schema: '', username: '', password: '' };
  const { id, name, host, port, schema, username, configVersion } = source;
  return { id, name, host, port, schema, username, expectedVersion: configVersion, password: '' };
}

type Target = Pick<OdsSourceInput, 'host' | 'port' | 'username'>;

function sameTarget(left: Target, right: Target) {
  return left.host.toLowerCase() === right.host.toLowerCase()
    && left.port === right.port && left.username === right.username;
}

export default function OdsSourceSettings({ onChanged }: { onChanged: (sources: OdsSourceView[]) => void }) {
  const lifetime = useRef<AbortController | null>(null);
  const [sources, setSources] = useState<OdsSourceView[]>();
  const [form, setForm] = useState<OdsSourceInput>();
  const [deleting, setDeleting] = useState<OdsSourceView>();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const original = sources?.find(item => item.id === form?.id);
  const passwordRequired = !form || !original?.passwordConfigured || !sameTarget(original, form);

  async function load(signal: AbortSignal) {
    try {
      const list = await listOdsSources(signal);
      setSources(list);
      return list;
    } catch (failure) {
      if (!signal.aborted) setError(failure instanceof Error ? failure.message : '无法加载数据源。');
    }
  }

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    void load(controller.signal);
    return () => controller.abort();
  }, []);

  function reset() {
    setMessage(''); setError(''); setForm(undefined); setDeleting(undefined);
  }

  async function submit(action: 'test' | 'save' | 'delete') {
    const signal = lifetime.current!.signal;
    setBusy(true); setError(''); setMessage('');
    try {
      if (action === 'test') {
        const result = await testOdsSource(form!, signal);
        setMessage(result.visibleTableCount ? `连接成功，可读取 ${result.visibleTableCount} 张原生表。尚未保存。`
          : '连接成功，未发现可读原生表。请核对 schema 和表权限。');
        return;
      }
      if (action === 'delete') await deleteOdsSource(deleting!.id, deleting!.configVersion, signal);
      else await saveOdsSource(form!, signal);
      reset();
      setMessage(action === 'delete' ? '数据源已删除。' : '数据源已保存。');
      const latest = await load(signal);
      if (latest && !signal.aborted) onChanged(latest);
    } catch (failure) {
      if (signal.aborted) return;
      if (failure instanceof ApiError && failure.code === 'ODS_VERSION_CONFLICT') {
        setForm(undefined); setDeleting(undefined);
        const latest = await load(signal);
        if (signal.aborted) return;
        const current = latest?.find(item => item.id === form?.id);
        if (current) setForm(fields(current));
        if (latest) setError('配置已在其他页面修改。已加载最新值，请重新核对后保存。');
        if (latest) onChanged(latest);
      } else {
        setError(failure instanceof Error ? failure.message : '数据源操作失败，请重试。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  function update(change: Partial<OdsSourceInput>) {
    const next = { ...form!, ...change };
    setForm(sameTarget(form!, next) ? next : { ...next, password: '' });
    setMessage(''); setError('');
  }

  return <section className="ods-settings" aria-labelledby="ods-heading">
    <div className="settings-heading">
      <h3 id="ods-heading">ODS 数据源</h3>
      {!form && !deleting && <button type="button" className="text-button" disabled={busy}
        onClick={() => { reset(); setForm(fields()); }}>添加数据源</button>}
    </div>
    <p className="field-help">请使用 StarRocks 只读账号。每份配置仅访问一个 schema 的原生表。查询结果会发送给当前模型并保留在会话中。</p>
    {!form && <ul className="ods-sources">{sources?.map(item => <li key={item.id}>
      <div className="ods-source-row">
        <div><strong>{item.name}</strong><span>{item.schema} · {item.host}:{item.port}</span></div>
        <button type="button" className="text-button" disabled={busy} onClick={() => { reset(); setForm(fields(item)); }}>编辑</button>
        <button type="button" className="text-button danger-button" disabled={busy} onClick={() => { reset(); setDeleting(item); }}>删除</button>
      </div>
      {deleting?.id === item.id && <div className="discard-confirmation">
        <p>删除“{item.name}”后，已绑定的会话将无法继续读取此来源。历史记录和 Git 草稿会保留。</p>
        <button type="button" className="text-button danger-button" disabled={busy} onClick={() => void submit('delete')}>确认删除</button>
        <button type="button" className="text-button" disabled={busy} onClick={reset}>取消</button>
      </div>}
    </li>)}</ul>}
    {form && <form className="account-form ods-editor" autoComplete="off" onSubmit={event => {
      event.preventDefault();
      const action = (event.nativeEvent as SubmitEvent).submitter?.getAttribute('value') === 'test' ? 'test' : 'save';
      if (action === 'save' && !form.name.trim()) { setError('请填写数据源名称。'); return; }
      void submit(action);
    }}>
      <fieldset disabled={busy}>
        <div><label htmlFor="ods-name">名称</label><input id="ods-name" value={form.name} onChange={e => update({ name: e.target.value })} /></div>
        <div><label htmlFor="ods-schema">Schema</label><input id="ods-schema" required value={form.schema} onChange={e => update({ schema: e.target.value })} /></div>
        <div><label htmlFor="ods-host">主机</label><input id="ods-host" required value={form.host} onChange={e => update({ host: e.target.value })} /></div>
        <div><label htmlFor="ods-port">端口</label><input id="ods-port" required type="number" min={1} max={65535} value={form.port || ''}
          onChange={e => update({ port: Number(e.target.value) })} /></div>
        <div><label htmlFor="ods-user">数据库用户名</label><input id="ods-user" required value={form.username} onChange={e => update({ username: e.target.value })} /></div>
        <div><label htmlFor="ods-password">密码</label><input id="ods-password" required={passwordRequired} type="password" autoComplete="new-password"
          placeholder={passwordRequired ? '请填写密码' : '留空保留原密码'} value={form.password} onChange={e => update({ password: e.target.value })} /></div>
      </fieldset>
      {original && (passwordRequired || original.schema !== form.schema) &&
        <p className="field-help">连接身份或库变更后，原会话将无法继续读取此来源。</p>}
      <div className="ods-actions">
        <button className="text-button" type="button" disabled={busy} onClick={reset}>取消</button>
        <button className="text-button" disabled={busy} value="test">测试连接</button>
        <button className="primary-button" disabled={busy} value="save">保存数据源</button>
      </div>
    </form>}
    {busy && <p role="status" className="field-help">正在处理…</p>}
    {message && <p role="status" className="field-help">{message}</p>}
    {error && <p role="alert" className="account-error">{error}</p>}
  </section>;
}
