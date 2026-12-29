import { useEffect, useRef, useState } from 'react';
import { Database, Loader2, Plus } from 'lucide-react';
import { AlertBanner } from './components/ui/AlertBanner';
import { Button } from './components/ui/Button';
import { Input } from './components/ui/Input';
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
  const targetChanged = original && form && !sameTarget(original, form);
  const canReusePassword = original?.passwordConfigured && !targetChanged;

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
        setMessage(result.visibleTableCount ? `连接成功，默认库中可见的表和视图共 ${result.visibleTableCount} 个。尚未保存。`
          : '连接成功，默认库中没有可见的表或视图。请核对库名和账号权限。');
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
    setForm(sameTarget(form!, next) ? next : { ...next, password: '', useEmptyPassword: undefined });
    setMessage(''); setError('');
  }

  return <section className="flex h-full flex-col" aria-labelledby="ods-heading">
    <div key={form ? 'editor' : 'list'} className="settings-panel scroll-pb-16 space-y-4">
      <div className="flex items-center justify-between gap-2">
        <h4 id="ods-heading" className="font-semibold">{form ? form.id ? '编辑数据源' : '新建数据源' : '数据源列表'}</h4>
        {!form && !deleting && <Button size="sm" disabled={busy}
          onClick={() => { reset(); setForm(fields()); }}><Plus />添加数据源</Button>}
      </div>
      <p className="text-xs leading-relaxed text-zinc-500">查询结果会发送给当前模型并保留在会话中。</p>
      {!form && sources?.length === 0 && <div className="rounded-xl border border-dashed border-zinc-200 px-4 py-10 text-center text-zinc-500">
        <Database className="mx-auto mb-3 size-6" />添加数据源后，即可在对话中选择。
      </div>}
      {!form && <ul className="space-y-3">{sources?.map(item => <li key={item.id} className="rounded-xl border border-zinc-200 p-4">
        <div className="flex flex-wrap items-center justify-between gap-3 sm:gap-4">
          <div className="min-w-0 w-full wrap-anywhere sm:flex-1">
            <strong className="font-medium">{item.name}</strong>
            <p className="mt-1 font-mono text-xs text-zinc-500 tabular-nums">{item.schema} · {item.host}:{item.port}</p>
          </div>
          <div className="ml-auto flex gap-2">
            <Button variant="secondary" size="sm" disabled={busy} onClick={() => { reset(); setForm(fields(item)); }}>编辑</Button>
            <Button variant="danger" size="sm" disabled={busy} onClick={() => { reset(); setDeleting(item); }}>删除</Button>
          </div>
        </div>
        {deleting?.id === item.id && <AlertBanner tone="warning" className="mt-4">
          删除“{item.name}”后，已绑定的会话将无法继续读取此来源。历史记录和 Git 草稿会保留。
          <div className="mt-3 flex flex-wrap justify-end gap-2">
            <Button variant="secondary" size="sm" disabled={busy} onClick={reset}>取消</Button>
            <Button variant="danger-solid" size="sm" disabled={busy} onClick={() => void submit('delete')}>确认删除</Button>
          </div>
        </AlertBanner>}
      </li>)}</ul>}
      {form && <form className="rounded-xl border border-zinc-200 p-4 sm:p-5" autoComplete="off" onSubmit={event => {
        event.preventDefault();
        const action = (event.nativeEvent as SubmitEvent).submitter?.getAttribute('value') === 'test' ? 'test' : 'save';
        if (action === 'save' && !form.name.trim()) { setError('请填写数据源名称。'); return; }
        void submit(action);
      }}>
        <fieldset disabled={busy} className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div>
            <label htmlFor="ods-name">名称</label>
            <Input id="ods-name" autoFocus value={form.name} onChange={e => update({ name: e.target.value })} />
          </div>
          <div>
            <label htmlFor="ods-schema">Schema</label>
            <Input id="ods-schema" required value={form.schema} onChange={e => update({ schema: e.target.value })} />
          </div>
          <div>
            <label htmlFor="ods-host">主机</label>
            <Input id="ods-host" required value={form.host} onChange={e => update({ host: e.target.value })} />
          </div>
          <div>
            <label htmlFor="ods-port">端口</label>
            <Input id="ods-port" className="font-mono tabular-nums" required type="number" min={1} max={65535}
              value={form.port || ''} onChange={e => update({ port: Number(e.target.value) })} />
          </div>
          <div>
            <label htmlFor="ods-user">数据库用户名</label>
            <Input id="ods-user" required value={form.username} onChange={e => update({ username: e.target.value })} />
          </div>
          <div>
            <label htmlFor="ods-password">密码</label>
            <Input id="ods-password" disabled={form.useEmptyPassword} type="password" autoComplete="new-password"
              placeholder={form.useEmptyPassword ? '空密码' : canReusePassword ? '留空保留原密码' : '可留空'}
              value={form.password} onChange={e => update({ password: e.target.value })} />
            {canReusePassword && <label className="mt-2 mb-0 flex cursor-pointer items-center gap-2 font-normal text-zinc-600">
              <input type="checkbox" className="size-4 accent-zinc-900" checked={form.useEmptyPassword ?? false}
                onChange={e => update({ useEmptyPassword: e.target.checked, password: '' })} />
              使用空密码
            </label>}
          </div>
        </fieldset>
        {original && (targetChanged || original.schema !== form.schema) &&
          <AlertBanner tone="warning" className="mt-4">连接身份或库变更后，原会话将无法继续读取此来源。</AlertBanner>}
        <div className="action-bar sticky -bottom-5 -mb-3 bg-white pb-3">
          <Button variant="ghost" size="sm" disabled={busy} onClick={reset}>取消</Button>
          <Button variant="secondary" size="sm" type="submit" disabled={busy} value="test">测试连接</Button>
          <Button size="sm" type="submit" disabled={busy} value="save">保存数据源</Button>
        </div>
      </form>}
    </div>
    {(busy || !sources || message || error) && <div className="max-h-1/3 shrink-0 space-y-2 overflow-y-auto px-4 pb-4 md:px-6">
      {(busy || (!sources && !error)) && <div role="status" className="flex items-center gap-2 text-zinc-600">
        <Loader2 className="animate-spin" />{busy ? '正在处理…' : '正在读取数据源…'}
      </div>}
      {message && <AlertBanner tone="success">{message}</AlertBanner>}
      {error && <AlertBanner tone="error">{error}</AlertBanner>}
    </div>}
  </section>;
}
