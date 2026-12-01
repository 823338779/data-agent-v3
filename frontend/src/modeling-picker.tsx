import { useEffect, useRef, useState, type FormEvent } from 'react'
import { createModelingSession, listModelingBranches, ModelingBranchConflict } from './chat-api'

const KEY = 'data-agent-modeling-create', LOAD_FAILED = '无法读取建模仓库分支，请检查仓库配置和访问权限。'
type Intent = {branch: string; id: string}

function saved(): Intent | null {
  try { return JSON.parse(sessionStorage.getItem(KEY) ?? 'null') } catch { return null }
}

/** 保存尚未确认的创建意图，网络断开后可用原请求键恢复任务。 */
export function ModelingPicker({onCreated}: {onCreated: (id: string) => void}) {
  const [branches, setBranches] = useState<string[]>([])
  const [branch, setBranch] = useState(() => saved()?.branch ?? '')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [loading, setLoading] = useState(true)
  const [revision, setRevision] = useState(0)
  const active = useRef<AbortController | null>(null)
  const submitting = useRef(false)
  useEffect(() => {
    const controller = new AbortController()
    active.current = controller
    setLoading(true)
    setError('')
    listModelingBranches(controller.signal).then(rows => {
      if (!controller.signal.aborted) setBranches(rows)
    }).catch(() => { if (!controller.signal.aborted) setError(LOAD_FAILED) })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [revision])

  async function create(event: FormEvent) {
    event.preventDefault()
    const signal = active.current?.signal
    if (!branch || !signal || signal.aborted || submitting.current) return
    submitting.current = true
    setBusy(true)
    setError('')
    try {
      const previous = saved()
      const intent = previous?.branch === branch ? previous : {branch, id: crypto.randomUUID()}
      sessionStorage.setItem(KEY, JSON.stringify(intent))
      const id = await createModelingSession(branch, intent.id, signal)
      if (!signal.aborted) { sessionStorage.removeItem(KEY); onCreated(id) }
    } catch (cause) {
      if (cause instanceof ModelingBranchConflict) sessionStorage.removeItem(KEY)
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : '创建任务失败，请重试。')
    } finally {
      submitting.current = false
      if (!signal.aborted) setBusy(false)
    }
  }

  return <div className="environment-picker"><form onSubmit={create}>
    <label>起点分支<select value={branch} disabled={busy || loading} onChange={event => setBranch(event.target.value)}>
      <option value="">请选择分支</option>
      {branches.map(name => <option key={name}>{name}</option>)}
    </select></label>
    <button className="create-session" disabled={!branches.includes(branch) || busy}>{busy ? '正在创建…' : '创建建模会话'}</button>
  </form>
  {loading && <span role="status">正在读取远程分支…</span>}
  {!loading && !branches.length && !error && <span>仓库暂无分支</span>}
  {error && <span role="alert">{error}</span>}
  {!loading && !busy && <button type="button" onClick={() => setRevision(n => n + 1)}>刷新分支</button>}
  </div>
}
