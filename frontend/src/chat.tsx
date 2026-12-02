import { memo, useEffect, useRef, useState } from 'react'
import Markdown from 'react-markdown'
import { listEnvironments, recentSessions, runAndRestore, restoreSession } from './chat-api'
import type { EditReceipt, Environment, Message, RecentSession, Run, Snapshot } from './chat-api'
import { ModelingPicker } from './modeling-picker'
import { EnvironmentPicker } from './environment-picker'
import { applyRunEvent, mergeRunSnapshot } from './chat-state'

const SESSION_PARAM = 'session'
const STARTED = 'run.started'
const RUNNING = 'RUNNING'
const USER = 'user', TOOL = 'tool'
const SEND = '发送', LINE_BREAK = 'Shift + Enter 换行'
const BUSY = 'busy', READY = 'ready', UNAVAILABLE = 'unavailable'
const labels: Record<string, string> = { current_time: '查询当前时间', convert_timezone: '换算时区', discover_dbt_assets: '读取环境资产', list_directory: '查看目录', read_file: '读取文件' }
const editStates: Record<string, string> = { PENDING: '等待远端核对', PUSHED: '已推送', UNCHANGED: '内容相同', HEAD_CHANGED: '分支冲突', NOT_SENT: '未送达' }
const MOBILE = '(max-width: 44rem)'
const DARK = 'dark', LIGHT = 'light', THEME_KEY = 'data-agent-v3.theme'
const NEW_CHAT = '新建对话', ENTER = 'Enter'
const ENVIRONMENT_LABEL = '环境', UNBOUND = '未绑定环境'
const LEGACY_HINT = '此历史会话仅供查看。请选择环境并新建对话。'
const SWITCH = '新建对话以切换环境', RETRY_OPEN = '重新打开会话', SELECT_FIRST = '请先选择环境并创建会话'
const QUESTION_HINT = '输入问题或继续追问…'
const EXAMPLES = ['当前环境有哪些指标？', 'UTC 现在几点？']
const NO_EMBEDS = ['img']
const dateFormat = new Intl.DateTimeFormat('zh-CN', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' })

function chatUrl(id?: string) {
  // 新建与切换均使用真实链接，浏览器前进、后退和分享沿用相同入口。
  const url = new URL(location.href)
  if (id) url.searchParams.set(SESSION_PARAM, id)
  else url.searchParams.delete(SESSION_PARAM)
  return url.toString()
}

// 已结束的轮次保持引用稳定，新文本到达时仅解析当前轮的 Markdown。
const Transcript = memo(function Transcript({ turn, receipts }: { turn: Run; receipts?: EditReceipt[] }) {
  return <article className="turn">{turn.messages.map((message, index) => {
    if (message.role === TOOL) return null
    if (message.role === USER) return <div className="question" key={index}>{message.content}</div>
    // 同一助手消息后的工具结果按调用 ID 关联，避免跨模型请求误配。
    const results = new Map<string | undefined, Message>()
    for (let pos = index + 1; pos < turn.messages.length && turn.messages[pos].role === TOOL; pos++) {
      const result = turn.messages[pos]
      results.set(result.toolCallId, result)
    }
    return <div className="answer" key={index}>
      {message.content && <div className="reply"><Markdown skipHtml disallowedElements={NO_EMBEDS}>
        {message.content}
      </Markdown></div>}
      {message.calls.map(call => {
        const result = results.get(call.id)
        const edit = receipts?.find(item => item.runId === turn.id && item.assistantSeq === index && item.callId === call.id)
        const status = edit ? editStates[edit.state] : result ? (result.success ? '完成' : '失败') : (turn.status === RUNNING ? '执行中' : '中断')
        return <details className="tool" key={call.id}><summary>
          <span>{labels[call.name] ?? call.name}</span><small>{status}</small></summary>
          <dl><dt>调用参数</dt><dd><pre>{call.arguments}</pre></dd>
            {edit && <><dt>远端核对结果</dt><dd><pre>{[status, edit.commitSha, ...edit.paths].join('\n')}</pre></dd></>}
            {result && <><dt>执行结果</dt><dd><pre>{result.content}</pre></dd></>}</dl>
        </details>
      })}
    </div>
  })}{turn.failure && <p className="error" role="alert">{turn.failure}</p>}</article>
})

export function Chat({ onSettings, credentialRevision }: { onSettings: () => void; credentialRevision: number }) {
  // 空地址展示新建入口；已有会话只以服务端快照确认绑定。
  const [session, setSession] = useState(() => new URL(location.href).searchParams.get(SESSION_PARAM) ?? '')
  const [environmentId, setEnvironmentId] = useState<Snapshot['environmentId']>()
  const [creationMode, setCreationMode] = useState<'QA' | 'MODELING'>()
  const [modeling, setModeling] = useState<Snapshot['modeling']>()
  const canChat = Boolean(environmentId || modeling)
  const [displayEnvironment, setDisplayEnvironment] = useState<Environment>()
  const [history, setHistory] = useState<Run[]>([])
  // 只有快照确认会话空闲后才能发送，恢复失败时保留历史供查看。
  const [activity, setActivity] = useState(session ? BUSY : READY)
  const busy = activity === BUSY
  const canSend = canChat && activity === READY
  const [question, setQuestion] = useState('')
  const [error, setError] = useState('')
  const [recent, setRecent] = useState<RecentSession[]>([])
  const [listError, setListError] = useState('')
  const [revision, setRevision] = useState(0)
  const [sidebar, setSidebar] = useState(() => !window.matchMedia(MOBILE).matches)
  const [theme, setTheme] = useState(() => {
    try { return localStorage.getItem(THEME_KEY) === DARK ? DARK : LIGHT } catch { return LIGHT }
  })
  const input = useRef<HTMLTextAreaElement>(null)
  const conversation = useRef<HTMLElement>(null)
  const follow = useRef(true)
  const sending = useRef(false)
  const sessionRef = useRef('')
  const lifecycle = useRef<AbortController | null>(null)

  useEffect(() => {
    // 主题仅影响本机界面，禁用浏览器存储时仍然允许临时切换。
    document.documentElement.dataset.theme = theme
    try { localStorage.setItem(THEME_KEY, theme) } catch { /* 存储不可用时保留当前页面的选择。 */ }
  }, [theme])

  useEffect(() => {
    // 独立刷新目录，列表加载失败时当前对话仍可继续。
    const controller = new AbortController()
    setListError('')
    recentSessions(controller.signal).then(rows => {
      if (!controller.signal.aborted) setRecent(rows)
    }).catch(() => {
      if (!controller.signal.aborted) setListError('最近会话加载失败')
    })
    return () => controller.abort()
  }, [revision])

  // 名称只用于展示。目录不可用时仍用已绑定的 ID 打开会话。
  useEffect(() => {
    if (!environmentId) return
    const controller = new AbortController()
    listEnvironments(controller.signal).then(rows => {
      if (!controller.signal.aborted) setDisplayEnvironment(rows.find(row => row.environmentId === environmentId))
    }).catch(() => {
      if (!controller.signal.aborted) setDisplayEnvironment(undefined)
    })
    return () => controller.abort()
  }, [environmentId, credentialRevision])

  function receive(state: Snapshot) {
    if (state.sessionId !== sessionRef.current) return
    // 未绑定的历史快照仍展示消息，仅绑定环境或建模分支的会话可以继续提问。
    setModeling(state.modeling)
    setEnvironmentId(state.environmentId)
    setHistory(previous => mergeRunSnapshot(previous, state.runs))
    setActivity(state.activeRunId ? BUSY : READY)
    setError('')
  }

  useEffect(() => {
    if (!session) return
    const controller = new AbortController()
    lifecycle.current = controller
    sessionRef.current = session
    async function load() {
      try {
        await restoreSession(session, receive, setError, controller.signal)
      } catch (cause) {
        if (!controller.signal.aborted) {
          setActivity(UNAVAILABLE)
          setError(cause instanceof Error ? cause.message : '会话加载失败')
        }
      }
    }
    void load()
    return () => { sessionRef.current = ''; controller.abort() }
  }, [session])

  // 创建成功后固定地址；刷新和分享均恢复同一环境及会话。
  function openCreated(id: string) {
    window.history.replaceState(null, '', chatUrl(id))
    setActivity(BUSY)
    setSession(id)
  }

  useEffect(() => {
    // 逐块跟随流式回复，用户向上翻阅时保留当前位置。
    const panel = conversation.current
    if (panel && follow.current) panel.scrollTop = panel.scrollHeight
  }, [history, busy])

  async function send() {
    // 同步拦住重复 Enter 和点击，直到恢复请求读到空闲快照。
    if (!question.trim() || !session || !canSend || sending.current) return
    const id = session
    const text = question.trim()
    const signal = lifecycle.current?.signal
    sending.current = true
    follow.current = true
    setActivity(BUSY)
    setError('')
    let accepted = false
    let restored = false
    try {
      await runAndRestore(id, text, event => {
        if (signal?.aborted || id !== sessionRef.current) return
        if (event.type === STARTED) {
          accepted = true
          setQuestion('')
          setRevision(value => value + 1)
        }
        setHistory(previous => applyRunEvent(previous, event, text))
      }, state => {
        receive(state)
        restored = !state.activeRunId
      }, setError, signal)
    } catch (cause) {
      if (signal?.aborted || id !== sessionRef.current) return
      if (!restored) setActivity(UNAVAILABLE)
      if (!accepted || !restored) setError(cause instanceof Error ? cause.message : '连接中断，请核对会话记录。')
    } finally {
      sending.current = false
      if (!signal?.aborted && id === sessionRef.current) setRevision(value => value + 1)
    }
  }

  // 桌面显示会话侧栏，窄屏使用同一个可收起的导航区。
  return <div className="workspace">
    <aside id="sessions" hidden={!sidebar} aria-label="会话侧栏">
      <a className="new-chat" href={chatUrl()}><span aria-hidden="true">＋</span>{NEW_CHAT}</a>
      <nav aria-label="最近会话">
        <h2>最近会话</h2>
        {recent.map(row => <a key={row.id} href={chatUrl(row.id)} title={row.title}
          aria-current={row.id === session ? 'page' : undefined}>
          <strong>{row.title}</strong><time dateTime={row.updatedAt}>{dateFormat.format(new Date(row.updatedAt))}</time>
        </a>)}
        {listError && <div className="list-error" role="alert">{listError} <button onClick={() => setRevision(value => value + 1)}>重试</button></div>}
      </nav>
      <footer><button onClick={() => setTheme(theme === DARK ? LIGHT : DARK)}>{theme === DARK ? '☀ 浅色' : '☾ 深色'}</button>
        <a href="/actuator/health">后端状态</a></footer>
    </aside>
    <main>
      <header><button className="panel-toggle" aria-controls="sessions" aria-expanded={sidebar}
        aria-label={sidebar ? '收起会话侧栏' : '展开会话侧栏'} onClick={() => setSidebar(!sidebar)}>
        <span aria-hidden="true" className="panel-icon" /></button><span>Data Agent</span>
        {modeling && <span className="bound-environment">从 {modeling.baseBranch} 创建 · {modeling.taskBranch} · <code title={modeling.lastConfirmedSha}>{modeling.lastConfirmedSha.slice(0, 12)}</code>
          {modeling.writeState === 'PENDING' && ' · 正在核对远端提交'}</span>}
        {!modeling && environmentId !== undefined && <span className="bound-environment">{ENVIRONMENT_LABEL} · {displayEnvironment?.environmentId === environmentId ? displayEnvironment.name : environmentId ?? UNBOUND}</span>}
        {session && <a className="switch-environment" href={chatUrl()}>{SWITCH}</a>}
        <button className="switch-environment" onClick={onSettings}>账号设置</button>
      </header>
      <section className="conversation" aria-label="对话记录" ref={conversation} onScroll={event => {
        const panel = event.currentTarget
        follow.current = panel.scrollHeight - panel.scrollTop - panel.clientHeight < 64
      }}>
        <div className="thread">
          <div className="welcome">欢迎使用 Data Agent</div>
          {!session && <div className="environment-picker" role="group" aria-label="会话用途">
            <button type="button" aria-pressed={creationMode === 'QA'} onClick={() => setCreationMode('QA')}>指标问答</button>
            <button type="button" aria-pressed={creationMode === 'MODELING'} onClick={() => setCreationMode('MODELING')}>模型编辑</button>
          </div>}
          {!session && creationMode === 'QA' && <EnvironmentPicker key={credentialRevision} onCreated={openCreated} />}
          {!session && creationMode === 'MODELING' && <ModelingPicker onCreated={openCreated} />}
          {environmentId && !history.length && !busy && !error && <div className="examples">{EXAMPLES.map(example =>
            <button key={example} onClick={() => { setQuestion(example); input.current?.focus() }}>{example}</button>)}</div>}
          {history.map(turn => <Transcript key={turn.id} turn={turn} receipts={modeling?.receipts} />)}
          {busy && <p className="status" role="status">{session ? '正在处理…' : '正在打开会话…'}</p>}
          {error && <p className="error" role="alert">{error} {session && activity === UNAVAILABLE &&
            <a className="switch-environment" href={chatUrl(session)}>{RETRY_OPEN}</a>}</p>}
        </div>
      </section>
    <form className="composer" onSubmit={event => { event.preventDefault(); void send() }}>
      <textarea id="question" ref={input} aria-label="消息" rows={2} value={question} disabled={!canSend}
        placeholder={environmentId === null && !modeling ? LEGACY_HINT : session ? QUESTION_HINT : SELECT_FIRST}
        onChange={event => setQuestion(event.target.value)} onKeyDown={event => {
          if (event.key === ENTER && !event.shiftKey && !event.nativeEvent.isComposing) {
            event.preventDefault(); void send()
          }
        }} />
      <div className="composer-tools"><span>{canSend && LINE_BREAK}</span>
        <button className="send" aria-label={SEND} title={SEND} disabled={!canSend || !question.trim()}>
          <span aria-hidden="true">↑</span></button></div>
    </form>
    </main>
  </div>
}
