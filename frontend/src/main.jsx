import React, { useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import Markdown from 'react-markdown'
import { readTurnStream } from './turn-stream.mjs'
import './style.css'

const API = '/api/sessions'
const LAST_SESSION = 'react-chat.session'
const SSE = 'text/event-stream'
const EXAMPLES = [
  { icon: '◷', title: '查询当地时间', text: '东京现在几点？', type: '时间工具' },
  { icon: '≡', title: '整理会议纪要', text: '请帮我整理会议纪要：周三发布新版本，小林负责回归测试，周二前完成。', type: '会议技能' },
]

async function request(path = '', payload, onEvent) {
  const response = await fetch(API + path, payload === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: onEvent ? SSE : 'application/json' },
    body: JSON.stringify(payload),
  })
  if (!response.ok) {
    const messages = { 400: '消息格式有误，请检查后重试。', 404: '会话不存在，请重新选择。',
      409: '此会话正在回复或存在请求冲突，请稍后重试。', 502: '模型调用失败，请检查模型服务是否运行以及模型配置是否正确。' }
    throw new Error(messages[response.status] || '服务暂时不可用，请检查连接后重试。')
  }
  if (!onEvent) return response.json()
  if (response.headers.get('content-type')?.split(';')[0].trim() !== SSE) {
    throw new Error('服务未返回 SSE 对话流，请确认已启动新版后端。')
  }
  return readTurnStream(response.body, onEvent)
}

const TOOL_STATUS = { running: '调用中', success: '已完成', failed: '失败' }

function ToolRecords({ tools }) {
  if (!tools?.length) return null
  return <section className="tool-records" aria-label="工具调用记录">{tools.map(call =>
    <details key={call.id}>
      <summary><code>{call.name}</code><span>{TOOL_STATUS[call.status]}</span></summary>
      <dl><dt>调用参数</dt><dd><pre>{call.arguments}</pre></dd>
        {call.result != null && <><dt>返回结果</dt><dd><pre>{call.result}</pre></dd></>}
      </dl>
    </details>)}</section>
}

function App() {
  const [sessions, setSessions] = useState([])
  const [active, setActive] = useState(null)
  const [turns, setTurns] = useState([])
  const [draft, setDraft] = useState('')
  const [pending, setPending] = useState(null)
  const [busy, setBusy] = useState(true)
  const [error, setError] = useState('')
  const [menu, setMenu] = useState(false)
  const retry = useRef(null)
  const end = useRef(null)
  const input = useRef(null)

  // 先读取目标会话的历史，再一起切换标题与正文。
  async function select(session) {
    const history = await request('/' + session.id + '/turns')
    setTurns(history)
    setPending(null)
    setActive(session)
    setDraft('')
    retry.current = null
    localStorage.setItem(LAST_SESSION, session.id)
    setMenu(false)
  }

  async function operate(action) {
    setBusy(true)
    setError('')
    try { await action() }
    catch (failure) { setError(failure.message || '连接失败，请重试。') }
    finally { setBusy(false) }
  }

  async function initialize() {
    const list = await request()
    setSessions(list)
    const session = list.find(item => item.id === localStorage.getItem(LAST_SESSION)) || list[0]
    if (session) await select(session)
  }
  useEffect(() => { void operate(initialize) }, [])
  useEffect(() => { end.current?.scrollIntoView({ block: 'nearest' }) }, [turns, pending])

  async function createSession() {
    const session = await request('', {})
    setSessions(list => [session, ...list])
    setActive(session)
    setTurns([])
    setPending(null)
    setDraft('')
    retry.current = null
    localStorage.setItem(LAST_SESSION, session.id)
    setMenu(false)
    return session
  }

  async function send() {
    if (busy || !draft.trim()) return
    const question = draft.trim()
    await operate(async () => {
      const session = active || await createSession()
      // 断线后重试同一内容仍使用原请求标识，避免重复写入。
      const last = retry.current
      const requestId = last?.session === session.id && last.question === question ? last.id : crypto.randomUUID()
      retry.current = { id: requestId, question, session: session.id }
      setPending({ question, answer: '', tools: [], failed: false })
      setDraft(question)
      try {
        // 将模型正文追加到当前回复；工具以调用标识匹配开始、结束事件。
        const turn = await request('/' + session.id + '/turns/stream', { requestId, question }, event => {
          if (event.type === 'delta') {
            setPending(current => ({ ...current, answer: current.answer + event.data }))
          } else if (event.type === 'tool') {
            setPending(current => {
              const call = event.data
              const tools = current.tools.some(item => item.id === call.id)
                ? current.tools.map(item => item.id === call.id ? call : item) : [...current.tools, call]
              return { ...current, tools }
            })
          }
        })
        setTurns(items => [...items, turn])
        setPending(null)
        setDraft('')
        retry.current = null
        const list = await request()
        setSessions(list)
        setActive(list.find(item => item.id === session.id) || session)
      } catch (failure) {
        setPending(current => current && { ...current, failed: true })
        throw failure
      }
    })
  }

  return <div className="workspace">
    {menu && <button className="shade" aria-label="关闭会话列表" onClick={() => setMenu(false)} />}
    <aside className={menu ? 'shown' : ''}>
      <div className="brand"><span className="brand-mark" aria-hidden="true">✳</span>对话手记</div>
      <button className="new" disabled={busy} onClick={() => operate(createSession)}><span>＋</span> 新建对话</button>
      <div className="list-heading">历史会话 <span>{sessions.length}</span></div>
      <nav aria-label="历史会话">{sessions.map(item =>
        <button key={item.id} disabled={busy} className={item.id === active?.id ? 'selected' : ''}
          aria-current={item.id === active?.id ? 'page' : undefined} onClick={() => operate(() => select(item))}>
          <span aria-hidden="true">◌</span><b>{item.title}</b>
        </button>)}
        {!busy && !sessions.length && <small>还没有历史会话</small>}
      </nav>
      <div className="sidebar-foot"><i /> 单用户工作区</div>
    </aside>
    <main>
      <header><button className="menu" aria-label="打开会话列表" onClick={() => setMenu(true)}>☰</button>
        <span>会话</span><em>/</em><strong>{active?.title || '新对话'}</strong></header>
      <section className="scroll" aria-label="聊天记录">
        {!turns.length && !pending && <div className="intro">
          <div className="paper-symbol" aria-hidden="true"><i/><i/><i/></div>
          <h1>从一条消息开始<span>。</span></h1>
          <p>写下问题，或选择一个话题开始对话。</p>
          <div className="examples">{EXAMPLES.map(example =>
            <button key={example.type} disabled={busy} onClick={() => { setDraft(example.text); input.current?.focus() }}>
              <span className="example-top"><b>{example.icon}</b>{example.type}</span>
              <strong>{example.title}<i>↗</i></strong>
            </button>)}</div>
        </div>}
        <div className="thread" aria-live="polite">{turns.map((turn, index) => <React.Fragment key={index}>
          <div className="question">{turn.question}</div>
          <article><div className="byline"><span>✳</span> 对话助手</div>
            <ToolRecords tools={turn.tools}/><Markdown>{turn.answer}</Markdown></article>
        </React.Fragment>)}
          {pending && <><div className="question">{pending.question}</div>
            <article><div className="byline"><span>✳</span> 对话助手</div>
              <ToolRecords tools={pending.tools}/><Markdown>{pending.answer}</Markdown>
              {pending.failed ? <p className="waiting">本轮回复中断</p>
                : !pending.answer && <p className="waiting">助手正在回复…</p>}
            </article></>}
          <div ref={end}/>
        </div>
      </section>
      <footer>
        {error && <div role="alert" className="error">{error} <button disabled={busy} onClick={() => operate(initialize)}>重新加载</button></div>}
        <form onSubmit={event => { event.preventDefault(); void send() }}>
          <textarea ref={input} aria-label="消息" placeholder="输入消息…" maxLength={16000} value={draft}
            disabled={busy} onChange={event => setDraft(event.target.value)}
            onKeyDown={event => {
              if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                event.preventDefault(); void send()
              }
            }}/>
          <div className="composer-bar"><span>ReactAgent</span>
            <button className="send" disabled={busy || !draft.trim()} aria-label="发送消息">↑</button></div>
        </form>
        <small>Enter 发送 <span>·</span> Shift + Enter 换行</small>
      </footer>
    </main>
  </div>
}

createRoot(document.getElementById('root')).render(<App />)
