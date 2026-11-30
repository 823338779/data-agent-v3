const SESSION = '/api/auth/session', LOGIN = '/api/auth/login', LOGOUT = '/api/auth/logout'
const BINDING = '/api/account/platform-binding', CSRF = 'X-CSRF-TOKEN'
const JSON_HEADERS = { 'Content-Type': 'application/json' }
export const SESSION_EXPIRED = 'agent-session-expired'

/** 登录后由同源页面持有 CSRF 值，页面刷新后重新向服务端读取。 */
let csrfToken = ''

type OwnerSession = { authenticated: boolean; csrfToken: string }
export type Binding = {
  state: 'UNBOUND' | 'CONNECTED' | 'DISCONNECTED' | 'INVALID' | 'UNAVAILABLE'
  version: number
  tenantId: string | null
  identityId: string | null
  subject: string | null
  displayName: string | null
  credentialId: string | null
  expiresAt: string | null
}

export async function ownerFetch(path: string, request: RequestInit = {}) {
  const headers = new Headers(request.headers)
  const write = request.method && request.method !== 'GET'
  if (csrfToken && write) headers.set(CSRF, csrfToken)
  const response = await fetch(path, { ...request, headers })
  if (response.status === 401 && path !== LOGIN) expireSession()
  if (response.status === 403 && write && path !== LOGIN) {
    // CSRF 拒绝也可能表示会话已过期。刷新状态，原操作由用户决定是否再次提交。
    const current = await currentSession(request.signal ?? undefined).catch(() => undefined)
    if (current && !current.authenticated) expireSession()
  }
  return response
}

function expireSession() {
  csrfToken = ''
  if (typeof window !== 'undefined') window.dispatchEvent(new Event(SESSION_EXPIRED))
}

export async function currentSession(signal?: AbortSignal): Promise<OwnerSession> {
  const response = await ownerFetch(SESSION, { signal })
  if (!response.ok) throw new Error('无法读取登录状态')
  const session: OwnerSession = await response.json()
  csrfToken = session.csrfToken
  return session
}

export async function loginOwner(username: string, password: string) {
  // 用当前会话的 CSRF 值提交用户填写的账号和原始密码。
  await currentSession()
  const response = await ownerFetch(LOGIN, { method: 'POST', body: new URLSearchParams({ username, password }) })
  if (!response.ok) throw new Error('登录失败，请检查账号密码或启动配置')
  return currentSession()
}

export async function logoutOwner() {
  const response = await ownerFetch(LOGOUT, { method: 'POST' })
  if (!response.ok && response.status !== 401) throw new Error('无法退出登录，请重试')
  csrfToken = ''
}

async function bindingRequest(request: RequestInit): Promise<Binding> {
  const response = await ownerFetch(BINDING, request)
  if (!response.ok) {
    if (response.status === 403) throw new Error('请求校验失败，请重试')
    const error = await response.json().catch(() => ({}))
    throw new Error(error.message ?? '无法更新指标平台绑定')
  }
  return response.json()
}

export function binding(signal?: AbortSignal) { return bindingRequest({ signal }) }

export function bindPlatform(token: string, expectedVersion: number) {
  return bindingRequest({ method: 'PUT', headers: JSON_HEADERS, body: JSON.stringify({ token, expectedVersion }) })
}

export function disconnectPlatform(expectedVersion: number) {
  return bindingRequest({ method: 'DELETE', headers: JSON_HEADERS, body: JSON.stringify({ expectedVersion }) })
}
