import React, { memo, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import Markdown from 'react-markdown'
import Icon from './icons.jsx'
import { readTurnStream } from './turn-stream.mjs'
import './style.css'

const API = '/api/sessions'
const LAST_SESSION = 'react-chat.session'
const SSE = 'text/event-stream'
const EXAMPLES = [
  { icon: 'chart', title: '理解指标', text: '从当前 Git 仓库查找支付客单价的定义，并解释它的计算口径。' },
  { icon: 'folder', title: '浏览仓库', text: '列出当前 Git 仓库的根目录。' },
  { icon: 'notes', title: '整理会议纪要', text: '整理会议纪要：周三发布新版本，小林负责回归测试，周二前完成。' },
  { icon: 'clock', title: '查询当地时间', text: '东京现在几点？' },
]
const TOOL_NAMES = {
  git_list: '浏览 Git 目录', git_search: '搜索 Git 仓库', git_read: '读取 Git 文件',
  search_assets: '检索数据资产', search_metrics: '搜索指标', get_metric_definition: '读取指标定义',
  list_metric_dimensions: '查询指标维度', read_resource_source: '读取资源源码',
  list_directory: '浏览目录', read_file: '读取文件', edit_model_files: '修改模型文件',
  current_time: '查询当地时间', convert_time_zone: '换算时区', days_between: '计算日期差',
  calculate: '计算表达式', memory: '长期记忆', read_skill: '读取技能',
  generate_office: '生成 Office 文件',
}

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

function readable(value) {
  try {
    const parsed = JSON.parse(value)
    return typeof parsed === 'string' ? parsed : JSON.stringify(parsed, null, 2)
  } catch { return value }
}

function ToolRecords({ tools }) {
  if (!tools?.length) return null
  return <section className="tool-records" aria-label="工具调用记录">{tools.map(call =>
    <details key={call.id}>
      <summary><Icon name="tool" size={15}/><b>{TOOL_NAMES[call.name] || call.name}</b>
        <span className={call.status === 'failed' ? 'failed' : 'complete'}>{call.status === 'failed' ? '失败' : '已完成'}</span>
        <Icon name="chevron" size={14}/></summary>
      <dl><dt>工具</dt><dd><code>{call.name}</code></dd><dt>调用参数</dt><dd><pre>{readable(call.arguments)}</pre></dd>
        {call.result != null && <><dt>返回结果</dt><dd><pre>{readable(call.result)}</pre></dd></>}
      </dl>
    </details>)}</section>
}

function Downloads({ tools }) {
  return tools?.filter(call => call.name === 'generate_office' && call.status === 'success').map(call => {
    try {
      const file = JSON.parse(call.result)
      if (/^\/api\/sessions\/[a-f0-9-]{36}\/artifacts\/[a-f0-9-]{36}$/.test(file.url)) {
        return <p key={call.id}><a href={file.url} download>{file.filename}</a></p>
      }
    } catch { /* 历史记录可能只包含文本回执。 */ }
    return null
  })
}

const Turn = memo(function Turn({ turn, streaming = false }) {
  return <section className="turn">
    <div className="question">{turn.question}</div>
    <article><div className="byline"><span className="mini-mark"><Icon name="notebook" size={15}/></span>对话助手</div>
      <ToolRecords tools={turn.tools}/><div className="markdown"><Markdown>{turn.answer}</Markdown></div>
      {!streaming && !turn.failed && <Downloads tools={turn.tools}/>}
      {turn.failed ? <p className="interrupted">本轮回复中断</p>
        : streaming && <p className="waiting"><i/>{turn.answer ? '正在生成' : '正在回复…'}</p>}
    </article>
  </section>
})

function Welcome({ choose, busy }) {
  return <section className="intro" aria-label="开始对话">
    <div className="welcome">
      <div><h1>从一条消息开始<span>。</span></h1><p>写下问题，或从下面的任务开始。</p></div>
      <div className="folio" aria-hidden="true"><div className="sheet back"/><div className="sheet ruled"/>
        <div className="cover"><span className="book-mark"><Icon name="layers" size={35}/></span><i/></div>
      </div>
    </div>
    <div className="examples">{EXAMPLES.map(example =>
      <button key={example.icon} disabled={busy} onClick={() => choose(example.text)}>
        <span className={'example-icon ' + example.icon}><Icon name={example.icon} size={19}/></span>
        <span className="example-copy"><strong>{example.title}</strong><small>{example.text}</small></span>
        <Icon name="insert" size={15}/>
      </button>)}</div>
  </section>
}

function App() {
  const [sessions, setSessions] = useState([])
  const [active, setActive] = useState(null)
  const [turns, setTurns] = useState([])
  const [draft, setDraft] = useState('')
  const [pending, setPending] = useState(null)
  const [busy, setBusy] = useState(true)
  const [loaded, setLoaded] = useState(false)
  const [error, setError] = useState('')
  const [query, setQuery] = useState('')
  const [sidebar, setSidebar] = useState(() => !matchMedia('(max-width: 760px)').matches)
  const [narrow, setNarrow] = useState(() => matchMedia('(max-width: 760px)').matches)
  const [away, setAway] = useState(false)
  const drafts = useRef(new Map())
  const retries = useRef(new Map())
  const follow = useRef(true)
  const scroller = useRef(null)
  const input = useRef(null)
  const navToggle = useRef(null)
  const drawerClose = useRef(null)
  const modal = narrow && sidebar

  useEffect(() => {
    const media = matchMedia('(max-width: 760px)')
    const resize = () => { setNarrow(media.matches); setSidebar(!media.matches) }
    media.addEventListener('change', resize)
    return () => media.removeEventListener('change', resize)
  }, [])
  useEffect(() => {
    if (!modal) return
    drawerClose.current?.focus()
    const esc = event => { if (event.key === 'Escape') setSidebar(false) }
    window.addEventListener('keydown', esc)
    return () => { window.removeEventListener('keydown', esc); navToggle.current?.focus() }
  }, [modal])
  useLayoutEffect(() => {
    if (follow.current && scroller.current) scroller.current.scrollTop = scroller.current.scrollHeight
  }, [turns, pending])
  useLayoutEffect(() => {
    if (!input.current) return
    input.current.style.height = 'auto'
    input.current.style.height = input.current.scrollHeight + 'px'
  }, [draft])

  function activate(session, history) {
    if (active) drafts.current.set(active.id, draft)
    setLoaded(true)
    follow.current = true
    setAway(false)
    setActive(session)
    setTurns(history)
    setPending(null)
    setDraft(drafts.current.get(session.id) || '')
    localStorage.setItem(LAST_SESSION, session.id)
    if (narrow) setSidebar(false)
  }

  async function select(session) {
    const history = await request('/' + session.id + '/turns')
    activate(session, history)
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
    setLoaded(true)
  }
  useEffect(() => { void operate(initialize) }, [])

  async function createSession() {
    const session = await request('', {})
    setSessions(list => [session, ...list])
    activate(session, [])
    setQuery('')
    return session
  }

  async function send() {
    if (busy || !draft.trim()) return
    const question = draft.trim()
    await operate(async () => {
      const session = active || await createSession()
      const last = retries.current.get(session.id)
      const requestId = last?.question === question ? last.id : crypto.randomUUID()
      retries.current.set(session.id, { id: requestId, question })
      follow.current = true
      setAway(false)
      setPending({ question, answer: '', tools: [] })
      setDraft('')
      try {
        const turn = await request('/' + session.id + '/turns/stream', { requestId, question }, event => {
          if (event.type === 'delta') setPending(current => ({ ...current, answer: current.answer + event.data }))
          if (event.type === 'tool') setPending(current => ({ ...current, tools: [...current.tools, event.data] }))
        })
        setTurns(items => [...items, turn])
        setPending(null)
        drafts.current.delete(session.id)
        retries.current.delete(session.id)
      } catch (failure) {
        setDraft(question)
        setPending(current => ({ ...current, failed: true }))
        throw failure
      }
      // 回复已经提交，列表刷新失败时仍保留已完成的消息。
      const list = await request()
      setSessions(list)
      setActive(list.find(item => item.id === session.id) || session)
    })
    if (document.activeElement === document.body) input.current?.focus({ preventScroll: true })
  }

  function watchScroll() {
    const el = scroller.current
    follow.current = el.scrollHeight - el.clientHeight - el.scrollTop < 72
    setAway(!follow.current)
  }
  const filtered = sessions.filter(item => item.title.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()))
  const empty = loaded && !turns.length && !pending

  return <div className={'workspace' + (sidebar ? ' sidebar-open' : '')}>
    {modal && <button className="shade" aria-label="关闭导航遮罩" tabIndex={-1} onClick={() => setSidebar(false)}/>}
    <aside id="session-sidebar" aria-label="会话导航" role={modal ? 'dialog' : undefined}
      aria-modal={modal || undefined} inert={!sidebar}>
      <div className="brand"><span className="brand-mark"><Icon name="notebook" size={24}/></span>对话手记
        {modal && <button ref={drawerClose} className="icon-button" aria-label="关闭会话列表" onClick={() => setSidebar(false)}><Icon name="close"/></button>}</div>
      <button className="new" disabled={busy} onClick={() => operate(createSession)}><Icon name="plus"/>新建对话</button>
      <label className="search"><Icon name="search" size={16}/><input type="search" aria-label="搜索会话" placeholder="搜索会话" value={query} onChange={e => setQuery(e.target.value)}/></label>
      <div className="list-heading">历史会话 <span>{filtered.length}</span></div>
      <nav aria-label="历史会话">{filtered.map(item =>
        <button key={item.id} disabled={busy} title={item.title} aria-current={item.id === active?.id ? 'page' : undefined}
          onClick={() => operate(() => select(item))}><Icon name="chat" size={16}/><b>{item.title}</b></button>)}
        {!busy && !filtered.length && <p>{query.trim() ? '没有匹配的会话' : '还没有历史会话'}</p>}
      </nav>
      <div className="sidebar-foot"><span><Icon name="user" size={17}/></span>单用户工作区</div>
    </aside>
    <main inert={modal}>
      <header><button ref={navToggle} className="icon-button" aria-label={sidebar ? '收起会话列表' : '打开会话列表'}
        aria-expanded={sidebar} aria-controls="session-sidebar" onClick={() => setSidebar(!sidebar)}><Icon name="panel"/></button>
        <span className="crumb">工作区</span><Icon name="chevron" size={13}/><strong>{active?.title || '新对话'}</strong></header>
      <div className="scroll" ref={scroller} onScroll={watchScroll} aria-label="聊天记录" role="region" tabIndex={0}>
        {empty && <Welcome busy={busy} choose={text => { setDraft(text); input.current?.focus() }}/>}
        {!loaded && busy && <p className="load-note" role="status">正在读取会话…</p>}
        {(turns.length > 0 || pending) && <div className="thread">{turns.map((turn, index) => <Turn key={index} turn={turn}/>)}
          {pending && <Turn turn={pending} streaming={!pending.failed}/>}</div>}
      </div>
      <footer>
        <span className="sr-only" role="status">{pending && !pending.failed ? '助手正在回复' : turns.length ? '回复已加载' : ''}</span>
        {away && (turns.length > 0 || pending) && <button className="jump" onClick={() => { scroller.current.scrollTop = scroller.current.scrollHeight }}><Icon name="down" size={14}/>回到最新</button>}
        {error && <div role="alert" className="error"><span>{error}</span><button disabled={busy} onClick={() => pending?.failed && draft.trim() ? send() : operate(initialize)}>
          {pending?.failed && draft.trim() ? '重新发送' : '重新加载'}</button></div>}
        <form onSubmit={event => { event.preventDefault(); void send() }}>
          <textarea ref={input} aria-label="消息" placeholder="输入你的问题…" rows={1} maxLength={16000} value={draft}
            readOnly={busy} onChange={event => setDraft(event.target.value)}
            onKeyDown={event => {
              if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                event.preventDefault(); void send()
              }
            }}/>
          <div className="composer-bar"><span className="engine"><Icon name="layers" size={15}/>ReactAgent</span>
            <div className="send-controls"><small>Enter 发送 · Shift + Enter 换行</small>
              <button className="send" disabled={busy || !draft.trim()} aria-label="发送消息"><Icon name="up"/></button></div></div>
        </form>
      </footer>
    </main>
  </div>
}

createRoot(document.getElementById('root')).render(<App />)
