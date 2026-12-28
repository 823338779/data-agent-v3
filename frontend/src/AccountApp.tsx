import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { Loader2, RefreshCw } from 'lucide-react';
import { Brand } from './Icons';
import { Button } from './components/ui/Button';
import { Input } from './components/ui/Input';
import { AlertBanner } from './components/ui/AlertBanner';
import { ApiError, currentAccount, invalidateIdentity, login, logout, onIdentityInvalidated, refreshCsrf, register } from './api';
import type { Account } from './api';

const App = lazy(() => import('./App'));

function AccountPanel({ children }: { children: ReactNode }) {
  return <main className="grid min-h-dvh place-items-center bg-zinc-50 p-4">
    <section className="w-full max-w-[400px] space-y-6 rounded-2xl border border-zinc-200 bg-white p-6 shadow-sm sm:p-8">
      <Brand />
      {children}
    </section>
  </main>;
}

function LoginForm({ notice }: { notice?: string }) {
  const [mode, setMode] = useState<'login' | 'register'>('login');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState(notice ?? '');
  const [error, setError] = useState('');

  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError('');
    setMessage('');
    try {
      if (mode === 'register') {
        const account = await register(username, password);
        setUsername(account.username);
        setMode('login');
        setMessage('账号已创建，请使用刚才的密码登录。');
      } else {
        await login(username, password);
      }
    } catch (failure) {
      if (!(failure instanceof DOMException && failure.name === 'AbortError')) setError(failure instanceof Error ? failure.message : '操作失败，请重试。');
    } finally {
      setPassword('');
      setBusy(false);
    }
  }

  const registering = mode === 'register';
  return <AccountPanel>
    <div>
      <h1 className="text-xl font-semibold tracking-tight">{registering ? '创建账号' : '登录你的账号'}</h1>
      <p className="mt-1.5 text-[13px] text-zinc-600">对话、记忆与仓库设置保存在你的账号中。</p>
    </div>
    <form className="space-y-4" onSubmit={event => void submit(event)}>
      <div>
        <label htmlFor="username">用户名</label>
        <Input className="h-10" id="username" name="username" autoComplete="username" autoCapitalize="none"
          spellCheck={false} required minLength={3} maxLength={64} pattern="[A-Za-z0-9_.\-]+"
          value={username} onChange={event => setUsername(event.target.value)} aria-describedby="username-help" disabled={busy} />
        <p id="username-help" className="field-help">3–64 位，可用字母、数字、下划线、点和短横线。字母不区分大小写。</p>
      </div>
      <div>
        <label htmlFor="password">密码</label>
        <Input className="h-10" id="password" name="password" type="password" required disabled={busy}
          autoComplete={registering ? 'new-password' : 'current-password'} value={password}
          onChange={event => setPassword(event.target.value)} aria-describedby={registering ? 'password-help' : undefined} />
        {registering && <p id="password-help" className="field-help">4–72 个 UTF-8 字节，中文等字符会占用多个字节。</p>}
      </div>
      {message && <AlertBanner tone="success">{message}</AlertBanner>}
      {error && <AlertBanner tone="error">{error}</AlertBanner>}
      <Button className="mt-1 w-full" size="lg" type="submit" disabled={busy}>
        {busy ? <><Loader2 className="animate-spin" />正在处理…</> : registering ? '注册账号' : '登录'}
      </Button>
    </form>
    <div className="flex items-center justify-center border-t border-zinc-100 pt-4 text-[13px] text-zinc-500">
      {registering ? '已有账号？' : '还没有账号？'}
      <Button variant="ghost" size="sm" className="px-1.5 text-[13px] text-zinc-900 hover:underline hover:underline-offset-4"
        disabled={busy} onClick={() => {
          setMode(registering ? 'login' : 'register');
          setError(''); setMessage(''); setPassword('');
        }}>{registering ? '返回登录' : '注册账号'}</Button>
    </div>
  </AccountPanel>;
}

type AuthState = { status: 'checking' } | { status: 'anonymous'; notice?: string } | { status: 'signed-in'; account: Account; generation: number } | { status: 'error'; message: string };

export default function AccountApp() {
  const [state, setState] = useState<AuthState>({ status: 'checking' });
  const revision = useRef(0);

  const reload = useCallback(async () => {
    const generation = ++revision.current;
    setState({ status: 'checking' });
    try {
      const [account] = await Promise.all([currentAccount(), refreshCsrf()]);
      if (generation === revision.current) setState({ status: 'signed-in', account, generation });
    } catch (failure) {
      if (generation !== revision.current) return;
      if (failure instanceof ApiError && failure.status === 401) setState({ status: 'anonymous' });
      else if (!(failure instanceof DOMException && failure.name === 'AbortError')) setState({ status: 'error', message: failure instanceof Error ? failure.message : '无法连接服务。' });
    }
  }, []);

  useEffect(() => {
    const connection = new BroadcastChannel('react-agent-account');
    let remoteChange = false;
    const unsubscribe = onIdentityInvalidated(() => {
      if (!remoteChange) connection.postMessage('identity-changed');
      void reload();
    });
    connection.onmessage = event => {
      if (event.data !== 'identity-changed') return;
      remoteChange = true;
      invalidateIdentity();
      remoteChange = false;
    };
    void reload();
    return () => { revision.current++; unsubscribe(); connection.close(); };
  }, [reload]);

  async function signOut() {
    revision.current++;
    setState({ status: 'checking' });
    try { await logout(); }
    catch (failure) {
      setState({ status: 'error', message: `退出未完成：${failure instanceof Error ? failure.message : '请重试。'}` });
    }
  }

  if (state.status === 'anonymous') return <LoginForm notice={state.notice} />;
  if (state.status === 'error') return <AccountPanel>
    <AlertBanner tone="error">{state.message}</AlertBanner>
    <Button variant="secondary" onClick={() => void reload()}><RefreshCw />重新连接</Button>
  </AccountPanel>;
  const loading = <AccountPanel>
    <div className="flex items-center gap-2 text-zinc-600" role="status">
      <Loader2 className="animate-spin" />{state.status === 'checking' ? '正在确认登录状态…' : '正在打开工作台…'}
    </div>
  </AccountPanel>;
  if (state.status === 'checking') return loading;
  return <Suspense fallback={loading}>
    <App key={`${state.account.userId}:${state.generation}`} account={state.account} onLogout={() => void signOut()} />
  </Suspense>;
}
