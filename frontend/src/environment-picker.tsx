import { useEffect, useRef, useState } from 'react'
import { createSession, listEnvironments } from './chat-api'
import type { Environment } from './chat-api'

const SELECT_ENVIRONMENT = '选择环境', SELECT_PROMPT = '请选择环境'
const CREATE = '创建会话', CREATING = '正在创建…', LOADING = '正在加载环境…'
const EMPTY = '暂无可用环境', RETRY = '重试', REFRESH = '刷新环境列表'
const LOAD_FAILED = '环境列表加载失败。'

/** 选择只属于当前新会话，确认后由服务端绑定，取消导航会释放未完成的请求。 */
export function EnvironmentPicker({ onCreated }: { onCreated: (id: string) => void }) {
  const [options, setOptions] = useState<Environment[] | null>(null)
  const [selected, setSelected] = useState('')
  const [error, setError] = useState('')
  const [creating, setCreating] = useState(false)
  const [revision, setRevision] = useState(0)
  const lifecycle = useRef<AbortController | null>(null)
  const submitting = useRef(false)

  // 刷新目录时清空选择，忽略上一次请求的迟到响应。
  useEffect(() => {
    const controller = new AbortController()
    lifecycle.current = controller
    setOptions(null)
    setSelected('')
    setError('')
    listEnvironments(controller.signal).then(rows => {
      if (!controller.signal.aborted) setOptions(rows)
    }).catch(cause => {
      if (!controller.signal.aborted) setError(cause instanceof Error && !(cause instanceof TypeError) ? cause.message : LOAD_FAILED)
    })
    return () => controller.abort()
  }, [revision])

  async function create() {
    // 提交期间锁定所选环境，避免连续确认创建多个会话。
    const signal = lifecycle.current?.signal
    if (!selected || submitting.current || !signal || signal.aborted) return
    submitting.current = true
    setCreating(true)
    setError('')
    try {
      const id = await createSession(selected, signal)
      if (!signal.aborted) onCreated(id)
    } catch (cause) {
      if (signal.aborted) return
      setError(cause instanceof TypeError ? '连接中断，请重试。' : cause instanceof Error ? cause.message : '会话创建失败。')
      submitting.current = false
      setCreating(false)
    }
  }

  // 空目录和加载失败均可重新读取，有可选项时由用户显式确认。
  return <div className="environment-picker">
    {options?.length ? <form onSubmit={event => { event.preventDefault(); void create() }}>
      <label>{SELECT_ENVIRONMENT}<select value={selected} disabled={creating} onChange={event => setSelected(event.target.value)}>
        <option value="" disabled>{SELECT_PROMPT}</option>
        {options.map(option => <option key={option.environmentId} value={option.environmentId}>{option.name}</option>)}
      </select></label>
      <button className="create-session" disabled={!selected || creating}>{creating ? CREATING : CREATE}</button>
    </form> : !error && <span role="status">{options ? EMPTY : LOADING}</span>}
    {error && <span className="error" role="alert">{error}</span>}
    {(error || options?.length === 0) && <button type="button" onClick={() => setRevision(value => value + 1)}>
      {options?.length ? REFRESH : RETRY}</button>}
  </div>
}
