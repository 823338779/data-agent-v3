import type { SandboxFile } from './types';

export type Account = { userId: string; username: string };
export type RepositoryConfig = { repository: string | null; tokenConfigured: boolean; platformTokenConfigured: boolean; configVersion: number; updatedAt: string };
export type RepositoryBlocker = { sessionId: string; title: string; repository: string | null; status: 'RUNNING' | 'DRAFT' | 'SUBMITTING' };
type Csrf = { token: string; headerName: string };

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string) { super(message); }
}

let identity = new AbortController();
let csrf: Promise<Csrf> | undefined;
const identityListeners = new Set<() => void>();

export function onIdentityInvalidated(listener: () => void) {
  identityListeners.add(listener);
  return () => { identityListeners.delete(listener); };
}

/** 一个身份周期的全部请求（含已经返回响应头的 SSE）一起取消。 */
export function invalidateIdentity() {
  identity.abort();
  identity = new AbortController();
  csrf = undefined;
  identityListeners.forEach(listener => listener());
}

export function refreshCsrf(): Promise<Csrf> {
  if (!csrf) {
    const signal = identity.signal;
    const request = fetch('/api/auth/csrf', { signal, credentials: 'same-origin', cache: 'no-store' })
      .then(async response => {
        if (!response.ok) throw new Error('无法获取安全凭据，请重试。');
        const value: Csrf = await response.json();
        signal.throwIfAborted();
        return value;
      }).catch(error => { if (csrf === request) csrf = undefined; throw error; });
    csrf = request;
  }
  return csrf;
}

export async function apiFetch(path: string, options: RequestInit = {}, authenticated = true): Promise<Response> {
  const signal = options.signal ? AbortSignal.any([identity.signal, options.signal]) : identity.signal;
  const headers = new Headers(options.headers);
  if (options.method && options.method !== 'GET') {
    const token = await refreshCsrf();
    signal.throwIfAborted();
    headers.set(token.headerName, token.token);
  }
  const response = await fetch(path, { ...options, headers, signal, credentials: 'same-origin', cache: 'no-store' });
  signal.throwIfAborted();
  if (!response.ok) {
    let failure = { code: 'REQUEST_FAILED', message: `请求失败（HTTP ${response.status}），请重试。` };
    if (response.headers.get('content-type')?.includes('application/json')) failure = await response.json();
    signal.throwIfAborted();
    if ((response.status === 401 && authenticated) || failure.code === 'CSRF_INVALID') invalidateIdentity();
    throw new ApiError(response.status, failure.code, failure.message);
  }
  return response;
}

export async function apiJson<T>(path: string, options?: RequestInit, authenticated = true): Promise<T> {
  const signal = identity.signal;
  const response = await apiFetch(path, options, authenticated);
  const body: T = await response.json();
  signal.throwIfAborted();
  options?.signal?.throwIfAborted();
  return body;
}

export const currentAccount = () => apiJson<Account>('/api/auth/me', undefined, false);
export const register = (username: string, password: string) => apiJson<Account>('/api/auth/register', {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ username, password }),
}, false);

export async function login(username: string, password: string) {
  await apiJson<Account>('/api/auth/login', { method: 'POST', body: new URLSearchParams({ username, password }) }, false);
  invalidateIdentity();
  await refreshCsrf();
}

export async function logout() {
  // 立即停止账号中的所有流；退出请求仍使用当前会话的 CSRF。
  identity.abort();
  identity = new AbortController();
  await apiFetch('/api/auth/logout', { method: 'POST' }, false);
  invalidateIdentity();
  await refreshCsrf();
}

export const fetchRepository = (signal?: AbortSignal) => apiJson<RepositoryConfig>('/api/account/repository', { signal });
export const fetchBlockers = (signal?: AbortSignal) => apiJson<RepositoryBlocker[]>('/api/account/repository/blockers', { signal });
export const savePlatformToken = (token: string, expectedVersion: number, signal?: AbortSignal) => apiJson<RepositoryConfig>('/api/account/metric-platform-token', {
  method: 'PUT', signal, headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ token, expectedVersion }),
});
export const saveRepository = (repository: string, token: string, expectedVersion: number, signal?: AbortSignal) => apiJson<RepositoryConfig>('/api/account/repository', {
  method: 'PUT', signal, headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ repository, ...(token ? { token } : {}), expectedVersion }),
});

export async function downloadSandboxFile(file: SandboxFile): Promise<void> {
  const response = await apiFetch(file.downloadUrl);
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = file.name.slice(file.name.lastIndexOf('/') + 1);
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export const discardDraft = (sessionId: string, signal?: AbortSignal) => apiFetch(`/api/conversations/${encodeURIComponent(sessionId)}/git-draft`, { method: 'DELETE', signal });

export type KnowledgeIndexStatus = 'PENDING' | 'INDEXED' | 'FAILED';

export type KnowledgeBaseSummary = {
  id: string;
  name: string;
  description: string;
  documentCount: number;
  updatedAt: string;
};

export type KnowledgeDocumentSummary = {
  id: string;
  knowledgeBaseId: string;
  title: string;
  indexStatus: KnowledgeIndexStatus;
  chunkCount: number;
  indexError: string | null;
  indexedAt: string | null;
  source: { type: 'FEISHU'; url: string; readError: string | null } | null;
  updatedAt: string;
};

export type KnowledgeDocumentDetail = KnowledgeDocumentSummary & {
  content: string;
};

export const listKnowledgeBases = (signal?: AbortSignal) =>
  apiJson<KnowledgeBaseSummary[]>('/api/knowledge-bases', { signal });

export const createKnowledgeBase = (payload: { name: string; description: string }, signal?: AbortSignal) =>
  apiJson<KnowledgeBaseSummary>('/api/knowledge-bases', {
    method: 'POST',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });

export const updateKnowledgeBase = (kbId: string, payload: { name: string; description: string }, signal?: AbortSignal) =>
  apiJson<KnowledgeBaseSummary>(`/api/knowledge-bases/${encodeURIComponent(kbId)}`, {
    method: 'PUT',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });

export const deleteKnowledgeBase = (kbId: string, signal?: AbortSignal) =>
  apiFetch(`/api/knowledge-bases/${encodeURIComponent(kbId)}`, { method: 'DELETE', signal });

export const listKnowledgeDocuments = (kbId: string, signal?: AbortSignal) =>
  apiJson<KnowledgeDocumentSummary[]>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents`, { signal });

export const getKnowledgeDocument = (kbId: string, docId: string, signal?: AbortSignal) =>
  apiJson<KnowledgeDocumentDetail>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}`, { signal });

export type KnowledgeSyncResult = {
  outcome: 'UPDATED' | 'UNCHANGED' | 'REINDEXED' | 'INDEX_FAILED';
  document: KnowledgeDocumentDetail;
};

export const bindFeishuDocument = (kbId: string, url: string, signal?: AbortSignal) =>
  apiJson<KnowledgeDocumentDetail>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents/feishu`, {
    method: 'POST',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ url }),
  });

export const syncKnowledgeDocument = (kbId: string, docId: string, signal?: AbortSignal) =>
  apiJson<KnowledgeSyncResult>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}/sync`,
    { method: 'POST', signal });

export const createKnowledgeDocument = (kbId: string, payload: { title: string; content: string }, signal?: AbortSignal) =>
  apiJson<KnowledgeDocumentDetail>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents`, {
    method: 'POST',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });

export const updateKnowledgeDocument = (kbId: string, docId: string, payload: { title: string; content: string }, signal?: AbortSignal) =>
  apiJson<KnowledgeDocumentDetail>(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}`, {
    method: 'PUT',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });

export const deleteKnowledgeDocument = (kbId: string, docId: string, signal?: AbortSignal) =>
  apiFetch(`/api/knowledge-bases/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}`, { method: 'DELETE', signal });
