import { useEffect, useState, type FormEvent } from 'react'
import { binding, bindPlatform, currentSession, disconnectPlatform, loginOwner, logoutOwner, SESSION_EXPIRED } from './account-api'
import type { Binding } from './account-api'
import { Chat } from './chat'

const STATE = {
  UNBOUND: '尚未绑定', CONNECTED: '已连接', DISCONNECTED: '已断开',
  INVALID: '令牌已过期或已撤销', UNAVAILABLE: '暂时无法验证连接',
}

export function AccountApp() {
  const [authenticated, setAuthenticated] = useState<boolean>()
  const [settings, setSettings] = useState(false)
  const [revision, setRevision] = useState(0)
  const [loadingError, setLoadingError] = useState('')

  useEffect(() => {
    const controller = new AbortController()
    const expire = () => { setAuthenticated(false); setSettings(false) }
    window.addEventListener(SESSION_EXPIRED, expire)
    currentSession(controller.signal).then(session => setAuthenticated(session.authenticated)).catch(() => {
      if (!controller.signal.aborted) setLoadingError('无法连接 Data Agent')
    })
    return () => { controller.abort(); window.removeEventListener(SESSION_EXPIRED, expire) }
  }, [])

  if (loadingError) return <div className="account-card" role="alert">{loadingError} <button onClick={() => location.reload()}>重试</button></div>
  if (authenticated === undefined) return <div className="account-card" role="status">正在读取登录状态…</div>
  if (!authenticated) return <OwnerLogin onLogin={() => setAuthenticated(true)} />

  // 打开设置时保留当前会话和正在消费的 SSE，退出登录时卸载会话视图。
  return <>
    <div hidden={settings}><Chat onSettings={() => setSettings(true)} credentialRevision={revision} /></div>
    {settings && <PlatformSettings onClose={() => setSettings(false)}
      onChange={() => setRevision(value => value + 1)}
      onLogout={() => { setSettings(false); setAuthenticated(false) }} />}
  </>
}

function OwnerLogin({ onLogin }: { onLogin: () => void }) {
  // 登录失败时保留账号，重新输入密码即可重试。
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy) return
    const account = username.trim()
    if (!account) {
      setError('请输入账号')
      return
    }
    setBusy(true)
    setError('')
    try {
      if ((await loginOwner(account, password)).authenticated) onLogin()
      else setError('登录未生效，请重试')
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '登录失败')
    } finally {
      setPassword('')
      setBusy(false)
    }
  }

  return <section className="account-card account-login" aria-labelledby="account-login">
    <h1 id="account-login">登录 Data Agent</h1>
    <form onSubmit={submit} aria-busy={busy}>
      <div className="account-login-field">
        <label htmlFor="owner-username">账号</label>
        <input id="owner-username" name="username" type="text" autoComplete="username"
          autoCapitalize="none" spellCheck={false} required readOnly={busy}
          value={username} onChange={event => setUsername(event.target.value)} />
      </div>
      <div className="account-login-field">
        <label htmlFor="owner-password">密码</label>
        <input id="owner-password" name="password" type="password" autoComplete="current-password"
          required readOnly={busy} value={password} onChange={event => setPassword(event.target.value)} />
      </div>
      <button className="account-primary" type="submit" disabled={busy}>
        {busy ? '正在登录…' : '登录'}
      </button>
    </form>
    {error && <p className="error" role="alert">{error}</p>}
  </section>
}

function PlatformSettings({ onClose, onChange, onLogout }: { onClose: () => void; onChange: () => void; onLogout: () => void }) {
  const [view, setView] = useState<Binding>()
  const [refresh, setRefresh] = useState(0)
  const [token, setToken] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    const controller = new AbortController()
    binding(controller.signal).then(next => {
      if (!controller.signal.aborted) setView(previous => !previous || next.version >= previous.version ? next : previous)
    }).catch(failure => {
      if (!controller.signal.aborted) setError(failure.message)
    })
    return () => controller.abort()
  }, [refresh])

  async function update(action: () => Promise<Binding | void>) {
    if (busy) return
    setBusy(true)
    setError('')
    try {
      const updated = await action()
      if (updated) { setView(updated); onChange() }
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '操作失败，请重试')
    } finally {
      setToken('')
      setBusy(false)
    }
  }

  return <section className="account-card" aria-labelledby="account-settings">
    <div className="account-actions"><button onClick={onClose}>返回对话</button>
      <button disabled={busy} onClick={() => void update(async () => { await logoutOwner(); onLogout() })}>退出登录</button></div>
    <h1 id="account-settings">账号设置</h1>
    <h2>指标平台</h2>
    {error && <p className="error" role="alert">{error}</p>}
    {view && <>
      <p role="status">{STATE[view.state]}</p>
      {view.identityId && <dl>
        <dt>平台账号</dt><dd>{view.displayName || view.subject}</dd>
        <dt>租户</dt><dd>{view.tenantId}</dd>
        {view.credentialId && <><dt>有效期</dt><dd>{view.expiresAt ? new Date(view.expiresAt).toLocaleString() : '永不过期'}</dd></>}
      </dl>}
      <form onSubmit={event => { event.preventDefault(); void update(() => bindPlatform(token.trim(), view.version)) }}>
        <label htmlFor="platform-token">Agent 访问令牌</label>
        <input id="platform-token" type="password" autoComplete="off" placeholder="mpat_…" required
          value={token} onChange={event => setToken(event.target.value)} />
        <button className="account-primary" disabled={busy || !token.trim()}>{view.credentialId ? '替换令牌' : '绑定令牌'}</button>
      </form>
    </>}
    <div className="account-actions">
      {view?.credentialId && <button disabled={busy} onClick={() => void update(() => disconnectPlatform(view.version))}>解除连接</button>}
      <button disabled={busy} onClick={() => { setError(''); setRefresh(value => value + 1) }}>刷新状态</button>
    </div>
  </section>
}
