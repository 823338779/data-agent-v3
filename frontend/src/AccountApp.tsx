import { useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import App from './App';
import { AgentMark } from './Icons';
import { ApiError, currentAccount, invalidateIdentity, login, logout, onIdentityInvalidated, refreshCsrf, register } from './api';
import type { Account } from './api';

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

  return <main className="account-screen">
    <section className="auth-panel" aria-labelledby="auth-title">
      <div className="brand"><AgentMark /><span>ReAct<span className="brand-dot">.</span></span></div>
      <h1 id="auth-title">{mode === 'login' ? '登录你的账号' : '创建账号'}</h1>
      <p className="account-help">对话、记忆与仓库设置保存在你的账号中。</p>
      <form className="account-form" onSubmit={event => void submit(event)}>
        <label htmlFor="username">用户名</label>
        <input id="username" name="username" autoComplete="username" autoCapitalize="none" spellCheck={false} required minLength={3} maxLength={64} pattern="[A-Za-z0-9_.\-]+" value={username} onChange={event => setUsername(event.target.value)} aria-describedby="username-help" disabled={busy} />
        <p id="username-help" className="field-help">3–64 个字母、数字、下划线、点或短横线，不区分大小写。</p>
        <label htmlFor="password">密码</label>
        <input id="password" name="password" type="password" autoComplete={mode === 'login' ? 'current-password' : 'new-password'} required value={password} onChange={event => setPassword(event.target.value)} disabled={busy} aria-describedby={mode === 'register' ? 'password-help' : undefined} />
        {mode === 'register' ? <p id="password-help" className="field-help">4–72 个 UTF-8 字节；中文等字符会占用多个字节。</p> : null}
        {message ? <p className="account-message" role="status">{message}</p> : null}
        {error ? <p className="account-error" role="alert">{error}</p> : null}
        <button className="primary-button" type="submit" disabled={busy}>{busy ? '正在处理…' : mode === 'login' ? '登录' : '注册账号'}</button>
      </form>
      <button className="text-button auth-switch" type="button" disabled={busy} onClick={() => { setMode(mode === 'login' ? 'register' : 'login'); setError(''); setMessage(''); setPassword(''); }}>{mode === 'login' ? '还没有账号？注册账号' : '已有账号？返回登录'}</button>
    </section>
  </main>;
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

  if (state.status === 'signed-in') return <App key={`${state.account.userId}:${state.generation}`} account={state.account} onLogout={() => void signOut()} />;
  if (state.status === 'anonymous') return <LoginForm notice={state.notice} />;
  return <main className="account-screen"><section className="auth-panel">
    <div className="brand"><AgentMark /><span>ReAct<span className="brand-dot">.</span></span></div>
    {state.status === 'checking' ? <p role="status">正在确认登录状态…</p> : <><p className="account-error" role="alert">{state.message}</p><button className="primary-button" onClick={() => void reload()}>重新连接</button></>}
  </section></main>;
}
