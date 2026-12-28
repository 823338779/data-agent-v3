import { memo, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { FormEvent, KeyboardEvent, ReactNode } from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { parseAgentConfig } from './config';
import { ExecutionPlanCard } from './ExecutionPlanCard';
import { normalizeIframeBlocks, ReplyCodeBlock, ReplyMarkdownContext } from './ReplyCodeBlock';
import { ReasoningBlock } from './ReasoningBlock';
import { TraceGroup, groupMessageParts } from './TraceGroup';
import { applyPlanUpdate, applyAgentEvent, finishResponse, updateResponse } from './conversation';
import { AgentMark, Icon } from './Icons';
import { fetchHistory, fetchRecent, mergeHistory, mergeRecent } from './history';
import { readAgentStream } from './stream';
import type { AgentConfig, AssistantMessage, Conversation, MessagePart, WorkflowAction } from './types';
import { ApiError, apiFetch, apiJson } from './api';
import type { Account } from './api';
import RepositorySettings from './RepositorySettings';
import OdsSourcePicker from './OdsSourcePicker';
import type { OdsChoice } from './OdsSourcePicker';
import KnowledgeBaseManager from './KnowledgeBaseManager';
import ConversationTitle from './ConversationTitle';
import { SandboxFiles } from './SandboxFiles';

type Connection =
  | { state: 'checking' }
  | { state: 'ready' | 'unconfigured'; config: AgentConfig }
  | { state: 'offline'; message: string };
/** 一个会话在本页面发起、仍可接收 SSE 的提问。 */
type ActiveChatRequest = {
  /** 页面卸载时只结束本浏览器的事件订阅。 */
  controller: AbortController;
};

const actionLabels: Record<WorkflowAction, string> = {
  commit: '提交当前草稿', keepDraft: '保留草稿', revise: '修改草稿',
  changeSpec: '变更需求', lookupCommit: '查询提交结果',
};
const requiresComment = (action?: WorkflowAction) => action === 'revise' || action === 'changeSpec';

function newConversation(id: string = crypto.randomUUID()): Conversation {
  return { id, title: '新对话', messages: [] };
}

function sessionIdFromPath() {
  return /^\/chat\/([a-zA-Z0-9_-]{1,100})\/?$/.exec(window.location.pathname)?.[1];
}

function conversationFromPath(): Conversation {
  const id = sessionIdFromPath();
  // 首条消息发送前，当前浏览器的空会话还没有服务端历史。
  if (!id || window.history.state?.newSessionId === id) return newConversation(id);
  return { id, title: '历史会话', messages: [], unloaded: true };
}

function pretty(value: string): string {
  try { return JSON.stringify(JSON.parse(value), null, 2); } catch { return value; }
}

function memoryConflict(result: string): boolean {
  try { return JSON.parse(result)?.status === 'conflict'; } catch { return false; }
}

function ToolCall({ part }: { part: Extract<MessagePart, { kind: 'tool' }> }) {
  const { tool } = part;
  if (tool.name === 'write_todos') return null;
  const memoryWrite = tool.name === 'memory_upsert' || tool.name === 'memory_delete' || tool.name === 'memory';
  const conflict = memoryWrite && tool.result !== null && memoryConflict(tool.result);
  const state = conflict ? 'error' : part.state;
  const name = tool.name === 'calculate' ? '计算'
    : ['current_time', 'currentTime'].includes(tool.name) ? '查询时间'
    : tool.name === 'run_python' ? '执行 Python'
    : tool.name === 'delegate_agent' ? '委派口径分析'
    : tool.name === 'startWorkFlow' ? '执行业务流程'
    : tool.name === 'search_knowledge' ? '检索知识库'
    : tool.name === 'web_search' ? '联网搜索'
    : tool.name === 'memory_search' ? '查询长期记忆'
    : tool.name === 'memory_upsert' ? '保存长期记忆'
    : tool.name === 'memory_delete' ? '删除长期记忆'
    : tool.name === 'memory' ? '长期记忆'
    : tool.name;
  const stateLabel = tool.name === 'ask_user' && state === 'pending' ? '等待回答'
    : { running: '执行中', success: '已完成', error: '执行失败', unknown: '结果未确认', skipped: '未执行', pending: '等待结果' }[state];
  return <details className={`trace-step tool-call tool-${state}`} open={tool.name === 'ask_user' && state === 'pending' ? true : undefined}>
    <summary className="trace-summary">
      {state === 'running' || state === 'pending' ? <span className="activity-dot" /> : <Icon name={state === 'success' ? 'tool' : 'alert'} className="trace-icon" />}
      <span className="tool-name">{name}</span>
      <span className="tool-state">{stateLabel}</span>
      {tool.durationMs !== null ? <span className="tool-duration">{tool.durationMs} ms</span> : null}
      <Icon name="chevron" className="trace-chevron" />
    </summary>
    <div className="tool-details">
      <div className="tool-details-bar"><span className="tool-method">{tool.name}</span></div>
      <div className="tool-details-section">
        <h3>调用参数</h3>
        <pre>{pretty(tool.arguments)}</pre>
      </div>
      <div className="tool-details-section">
        {tool.result !== null
          ? <><h3>执行结果</h3><pre className={tool.error || conflict ? 'tool-error-result' : ''}>{pretty(tool.result)}</pre></>
          : <p className="tool-pending">{state === 'running' || state === 'pending' ? '正在等待工具返回结果…' : state === 'unknown' ? '尚未收到工具回执。刷新会话可查看已保存的结果。' : '本次调用未返回结果。'}</p>}
      </div>
    </div>
  </details>;
}

function ToolCallAttachments({ part }: { part: Extract<MessagePart, { kind: 'tool' }> }) {
  const { tool } = part;
  const memoryWrite = tool.name === 'memory_upsert' || tool.name === 'memory_delete' || tool.name === 'memory';
  const conflict = memoryWrite && tool.result !== null && memoryConflict(tool.result);
  const state = conflict ? 'error' : part.state;
  return <>
    {conflict ? <p className="response-note note-failed" role="status">记忆已变化，请重新查询后再申请</p> : null}
    {tool.name === 'run_python' && state === 'success' && !tool.error && tool.result
      ? <SandboxFiles result={tool.result} /> : null}
  </>;
}

const markdownPlugins = [remarkGfm];
const markdownComponents = {
  pre: ReplyCodeBlock,
  a: ({ href, children }: React.ComponentProps<'a'>) => href
    ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
  img: ({ alt }: React.ComponentProps<'img'>) => <span className="image-description">{alt ? `[图片：${alt}]` : '[图片]'}</span>,
  table: ({ children }: React.ComponentProps<'table'>) => (
    <div className="markdown-table" role="region" aria-label="回复表格" tabIndex={0}>
      <table>{children}</table>
    </div>
  ),
};

export const AssistantReply = memo(function AssistantReply({ message, children, reviewing = false }: { message: AssistantMessage; children?: ReactNode; reviewing?: boolean }) {
  const [copyState, setCopyState] = useState<'idle' | 'copied' | 'failed'>('idle');
  const copyTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const text = message.parts.flatMap(part => part.kind === 'text' ? [part.text] : []).join('\n\n');
  useEffect(() => () => { if (copyTimer.current) clearTimeout(copyTimer.current); }, []);
  async function copy() {
    try {
      await navigator.clipboard.writeText(text);
      setCopyState('copied');
    } catch { setCopyState('failed'); }
    if (copyTimer.current) clearTimeout(copyTimer.current);
    copyTimer.current = setTimeout(() => setCopyState('idle'), 2500);
  }
  const waitingLabel = message.phase === 'tool' ? '正在处理工具结果'
    : message.phase === 'reasoning' ? '正在思考'
    : message.phase === 'model' ? '正在生成回答'
    : '正在连接模型';
  return <article className="assistant-message" aria-label="Agent 回复">
    <div className="message-heading"><span className="message-agent-icon"><AgentMark /></span><span>Agent</span></div>
    <div className="assistant-content">
      {message.plan && <ExecutionPlanCard plan={message.plan} reviewing={reviewing} />}
      {groupMessageParts(message.parts).map(block => {
        if (block.kind === 'text') {
          const markdown = normalizeIframeBlocks(block.part.text);
          return <div className="markdown" key={block.key}>
            <ReplyMarkdownContext value={{ text: markdown, state: message.state }}>
              <Markdown skipHtml remarkPlugins={markdownPlugins} components={markdownComponents}>{markdown}</Markdown>
            </ReplyMarkdownContext>
          </div>;
        }
        const active = message.state === 'streaming' && block.endsAtLast;
        if (block.items.length === 1 && block.items[0].kind === 'reasoning') {
          return <ReasoningBlock key={block.key} part={block.items[0]} active={active} />;
        }
        const hasPendingAskUser = block.items.some(item => item.kind === 'tool' && item.tool.name === 'ask_user' && item.state === 'pending');
        return <div className="trace-cluster" key={block.key}>
          <TraceGroup items={block.items} active={active} hasPendingAskUser={hasPendingAskUser}>
            {block.items.map((item, itemIndex) => item.kind === 'tool'
              ? <ToolCall key={`tool-${item.iteration}-${item.tool.id}`} part={item} />
              : <ReasoningBlock key={`reasoning-${item.iteration}-${itemIndex}`} part={item} active={active && itemIndex === block.items.length - 1} />)}
          </TraceGroup>
          {block.items.map(item => item.kind === 'tool'
            ? <ToolCallAttachments key={`attach-${item.iteration}-${item.tool.id}`} part={item} /> : null)}
        </div>;
      })}
      {message.state === 'streaming' ? <div className="response-progress" role="status"><span className="activity-dot" />{waitingLabel}</div> : null}
      {message.note ? <p className={`response-note note-${message.state}`} role="status"><Icon name={message.state === 'failed' ? 'alert' : message.state === 'stopped' ? 'stop' : 'alert'} />{message.note}</p> : null}
      {children}
      {text && message.state !== 'streaming' ? <div className="message-actions"><button type="button" className="text-button copy-button" onClick={() => void copy()} aria-label={copyState === 'copied' ? '回复已复制' : '复制回复'}><Icon name={copyState === 'copied' ? 'check' : 'copy'} />{copyState === 'copied' ? '已复制' : '复制'}</button><span className="copy-feedback" role="status">{copyState === 'failed' ? '复制失败，请选择文本手动复制。' : ''}</span></div> : null}
    </div>
  </article>;
});

function ConnectionNotice({ connection, retry }: { connection: Connection; retry: () => void }) {
  if (connection.state === 'ready') return null;
  if (connection.state === 'checking') return <div className="connection-check" role="status"><span className="activity-dot" />正在检查模型连接…</div>;
  return <section className="connection-notice" aria-labelledby="connection-title">
    <div className="connection-notice-heading"><Icon name={connection.state === 'offline' ? 'alert' : 'tool'} /><h2 id="connection-title">{connection.state === 'offline' ? '暂时无法连接后端服务' : '连接模型后，即可开始对话'}</h2></div>
    {connection.state === 'offline' ? <p>{connection.message}启动后端服务后，重新检查连接。</p> : <><p>请补全后端模型配置，然后重启服务。</p><div className="missing-variables">{connection.config.missing.map(variable => <code key={variable}>{variable}</code>)}</div><p className="connection-help">密钥仅在服务端配置，不会在浏览器中保存。</p></>}
    <button type="button" className="text-button retry-button" onClick={retry}><Icon name="refresh" />重新检查连接</button>
  </section>;
}

export default function App({ account, onLogout }: { account: Account; onLogout: () => void }) {
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [odsRevision, setOdsRevision] = useState(0);
  const [pendingOds, setPendingOds] = useState<Record<string, OdsChoice | undefined>>({});
  const [odsNotices, setOdsNotices] = useState<Record<string, string>>({});
  const loadedHistoryId = useRef<string | undefined>(undefined);
  const rejectedNewSessions = useRef(new Set<string>());
  const [knowledgeOpen, setKnowledgeOpen] = useState(false);
  const [workspace, setWorkspace] = useState(() => {
    const first = conversationFromPath();
    return { conversations: [first], selectedId: first.id };
  });
  const [listError, setListError] = useState(false);
  const [historyError, setHistoryError] = useState<string>();
  const [historyRevision, setHistoryRevision] = useState(0);
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [feedbackConflicts, setFeedbackConflicts] = useState<Record<string, boolean>>({});
  const [connection, setConnection] = useState<Connection>({ state: 'checking' });
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [isMobile, setIsMobile] = useState(() => window.matchMedia('(max-width: 760px)').matches);
  const [showJump, setShowJump] = useState(false);
  // 按会话管理请求，切换当前会话后，事件仍写回发起请求的回复。
  const activeRequestsBySession = useRef(new Map<string, ActiveChatRequest>());
  const configRequest = useRef<AbortController | null>(null);
  const textarea = useRef<HTMLTextAreaElement>(null);
  const scrollArea = useRef<HTMLDivElement>(null);
  const sidebar = useRef<HTMLElement>(null);
  const menuButton = useRef<HTMLButtonElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const followBottom = useRef(true);
  const composing = useRef(false);

  const selected = workspace.conversations.find(item => item.id === workspace.selectedId)!;
  const pendingSource = selected.odsBinding ? undefined : pendingOds[selected.id];
  const draft = Object.hasOwn(drafts, selected.id) ? drafts[selected.id] : '';
  const lastMessage = selected.messages.at(-1);
  const running = lastMessage?.role === 'assistant' && lastMessage.state === 'streaming';
  const ready = connection.state === 'ready';
  const pendingQuestion = selected.unloaded ? undefined : selected.pendingQuestion;
  const canReply = ready && !selected.unloaded && !running;
  const hasActions = Boolean(pendingQuestion?.actions?.length);
  const freeTextBlocked = pendingQuestion?.allowFreeText === false;
  const hasComment = draft.trim().length > 0 && draft.length <= 16000;
  const canSend = canReply && hasComment && !hasActions && !freeTextBlocked;
  const questionMessage = pendingQuestion?.options.length || hasActions
    ? [...selected.messages].reverse().find(message => message.role === 'assistant' && message.state !== 'streaming')
    : undefined;
  const history = workspace.conversations.filter(item => item.unloaded || item.messages.length > 0);
  const isNewConversation = !selected.unloaded && selected.messages.length === 0;

  useLayoutEffect(() => {
    const previousId = sessionIdFromPath();
    const url = new URL(window.location.href);
    url.pathname = '/chat/' + selected.id;
    if (url.searchParams.has('sessionId')) url.searchParams.delete('sessionId');
    const state = { newSessionId: isNewConversation ? selected.id : null };
    if (previousId && previousId !== selected.id) window.history.pushState(state, '', url);
    else window.history.replaceState(state, '', url);
  }, [selected.id, isNewConversation]);

  const loadConfig = useCallback(async () => {
    configRequest.current?.abort();
    const controller = new AbortController();
    configRequest.current = controller;
    setConnection({ state: 'checking' });
    try {
      const config = parseAgentConfig(await apiJson('/api/config', { signal: controller.signal }));
      if (!controller.signal.aborted) setConnection({ state: config.configured ? 'ready' : 'unconfigured', config });
    } catch (error) {
      if (!controller.signal.aborted) setConnection({ state: 'offline', message: error instanceof TypeError ? '请确认本地后端已启动。' : error instanceof Error ? error.message : '无法读取模型配置。' });
    }
  }, []);

  useEffect(() => {
    void loadConfig();
    const activeRequests = activeRequestsBySession.current;
    return () => {
      configRequest.current?.abort();
      activeRequests.forEach(run => run.controller.abort());
      activeRequests.clear();
    };
  }, [loadConfig]);

  useEffect(() => {
    const controller = new AbortController();
    setListError(false);
    void fetchRecent(controller.signal).then(items => {
      if (!controller.signal.aborted) setWorkspace(current => ({
        ...current, conversations: mergeRecent(current.conversations, items),
      }));
    }).catch(() => { if (!controller.signal.aborted) setListError(true); });
    return () => controller.abort();
  }, [historyRevision]);

  useEffect(() => {
    const id = selected.id;
    setHistoryError(undefined);
    if (!selected.unloaded && (!running || activeRequestsBySession.current.has(id))) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    async function load() {
      try {
        const snapshot = await fetchHistory(id, controller.signal);
        if (controller.signal.aborted || activeRequestsBySession.current.has(id)) return;
        rejectedNewSessions.current.delete(id);
        loadedHistoryId.current = id;
        setWorkspace(current => ({
          ...current, conversations: mergeHistory(current.conversations, snapshot, activeRequestsBySession.current.has(id)),
        }));
        // 历史版本落后时仍处于加载或运行中。合入最新终态或切换会话后，effect 清理会取消重读。
        timer = setTimeout(() => void load(), 1000);
      } catch (error) {
        if (controller.signal.aborted) return;
        if (error instanceof ApiError && error.status === 404 && rejectedNewSessions.current.delete(id)) {
          setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
            item.id === id ? newConversation(id) : item) }));
          return;
        }
        setHistoryError(error instanceof Error ? error.message : '无法读取对话记录。');
      }
    }
    void load();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [selected.id, selected.unloaded, running, historyRevision]);

  // 其他页面可能已首次绑定会话。只同步来源，保留本地草稿和刚接收的流式回复。
  useEffect(() => {
    const id = selected.id;
    if (selected.unloaded || running || !selected.messages.length) return;
    let request: AbortController | undefined;
    async function syncBinding() {
      request?.abort();
      const controller = new AbortController();
      request = controller;
      try {
        const snapshot = await fetchHistory(id, controller.signal);
        if (controller.signal.aborted || activeRequestsBySession.current.has(id) || !snapshot.odsBinding) return;
        setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
          item.id === id ? { ...item, odsBinding: snapshot.odsBinding } : item) }));
        setPendingOds(current => ({ ...current, [id]: undefined }));
      } catch {
        if (!controller.signal.aborted) {
          setOdsNotices(current => ({ ...current, [id]: '暂时无法同步会话的 ODS 来源，请刷新后核对。' }));
        }
      }
    }
    if (loadedHistoryId.current !== id) void syncBinding();
    loadedHistoryId.current = undefined;
    window.addEventListener('focus', syncBinding);
    return () => {
      request?.abort();
      window.removeEventListener('focus', syncBinding);
    };
  }, [selected.id, selected.unloaded, selected.messages.length, running]);

  useEffect(() => {
    const query = window.matchMedia('(max-width: 760px)');
    const change = () => { setIsMobile(query.matches); if (!query.matches) setSidebarOpen(false); };
    query.addEventListener('change', change);
    return () => query.removeEventListener('change', change);
  }, []);

  useEffect(() => {
    if (isMobile && sidebarOpen) closeButton.current?.focus();
  }, [isMobile, sidebarOpen]);

  useLayoutEffect(() => {
    if (followBottom.current && scrollArea.current) {
      scrollArea.current.scrollTop = scrollArea.current.scrollHeight;
      setShowJump(false);
    }
  }, [selected.id, selected.messages, connection.state]);

  useLayoutEffect(() => {
    if (!textarea.current) return;
    textarea.current.style.height = 'auto';
    textarea.current.style.height = `${Math.min(textarea.current.scrollHeight, 160)}px`;
  }, [draft]);

  function closeSidebar() {
    setSidebarOpen(false);
    requestAnimationFrame(() => menuButton.current?.focus());
  }

  function sidebarKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (!isMobile || !sidebarOpen) return;
    if (event.key === 'Escape') { event.preventDefault(); closeSidebar(); }
    if (event.key !== 'Tab') return;
    const buttons = sidebar.current?.querySelectorAll<HTMLElement>('a[href], button:not(:disabled)');
    if (!buttons?.length) return;
    const first = buttons[0];
    const last = buttons[buttons.length - 1];
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
    if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
  }

  const selectConversation = useCallback((conversation: Conversation) => {
    followBottom.current = true;
    setShowJump(false);
    setWorkspace(current => ({
      conversations: current.conversations.some(item => item.id === conversation.id)
        ? current.conversations : [conversation, ...current.conversations],
      selectedId: conversation.id,
    }));
    setSidebarOpen(false);
    if (!isMobile) textarea.current?.focus();
  }, [isMobile]);

  useEffect(() => {
    function restoreConversation() {
      setSettingsOpen(false);
      setKnowledgeOpen(false);
      selectConversation(conversationFromPath());
    }
    window.addEventListener('popstate', restoreConversation);
    return () => window.removeEventListener('popstate', restoreConversation);
  }, [selectConversation]);

  function chooseOds(id: string, source?: OdsChoice) {
    setPendingOds(current => ({ ...current, [id]: source }));
    setOdsNotices(current => ({ ...current, [id]: '' }));
  }

  function refreshOds(sources: OdsChoice[]) {
    setOdsRevision(value => value + 1);
    setPendingOds(current => {
      const pending: Record<string, OdsChoice> = {};
      for (const [sessionId, choice] of Object.entries(current)) {
        if (!choice) continue;
        const source = sources.find(item => item.id === choice.id && item.scopeVersion === choice.scopeVersion);
        if (source) {
          const { id, name, schema, scopeVersion } = source;
          pending[sessionId] = { id, name, schema, scopeVersion };
        }
      }
      return pending;
    });
    setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
      item.odsBinding && !activeRequestsBySession.current.has(item.id) ? { ...item, unloaded: true } : item) }));
    setHistoryRevision(value => value + 1);
  }

  function startConversation() {
    const empty = workspace.conversations.find(item => !item.unloaded && item.messages.length === 0 && !drafts[item.id] && !pendingOds[item.id]);
    selectConversation(empty ?? newConversation());
    textarea.current?.focus();
  }

  function logout() {
    window.history.replaceState(null, '', '/' + window.location.search + window.location.hash);
    onLogout();
  }

  function updateMessage(sessionId: string, messageId: string, update: (message: AssistantMessage) => AssistantMessage,
    questionUpdate?: Pick<Conversation, 'pendingQuestion'>) {
    setWorkspace(current => ({ ...current, conversations: updateResponse(current.conversations, sessionId, messageId, update, questionUpdate) }));
  }

  async function send(event?: FormEvent, option?: string, action?: WorkflowAction) {
    event?.preventDefault();
    if ((hasActions && !action) || (freeTextBlocked && option === undefined && !action) || (requiresComment(action) && !hasComment)) return;
    if (!(option === undefined && !action ? canSend : canReply) || activeRequestsBySession.current.has(selected.id)) return;
    const sessionId = selected.id;
    const message = action && !requiresComment(action) ? actionLabels[action] : option ?? draft.trim();
    const waiting = selected.messages.find(item => item.role === 'assistant' && item.plan?.status === 'WAITING_USER');
    const waitingRunId = waiting?.role === 'assistant' ? waiting.plan?.waitingRunId : undefined;
    const feedback = pendingQuestion
      ? { toolCallId: pendingQuestion.toolCallId, action, waitingRunId }
      : undefined;
    const choice = feedback ? undefined : pendingSource;
    const odsSelection = choice ? { dataSourceId: choice.id, scopeVersion: choice.scopeVersion } : undefined;
    setOdsNotices(current => ({ ...current, [sessionId]: '' }));
    const userMessage = { id: crypto.randomUUID(), role: 'user' as const, content: message };
    const answer: AssistantMessage = { id: crypto.randomUUID(), role: 'assistant', parts: [], state: 'streaming', phase: 'starting', note: null };
    const run = { controller: new AbortController() };
    activeRequestsBySession.current.set(sessionId, run);
    followBottom.current = true;
    setFeedbackConflicts(current => ({ ...current, [sessionId]: false }));
    if (!feedback) setDrafts(current => ({ ...current, [sessionId]: '' }));
    setWorkspace(current => ({ ...current, conversations: current.conversations.map(item => item.id === sessionId
      ? { ...item, title: item.messages.length ? item.title : message.replace(/\s+/g, ' ').slice(0, 28), messages: [...item.messages, userMessage, answer] }
      : item) }));
    let admitted = false;
    let reloadHistory = false;
    try {
      const response = await apiFetch('/api/chat/stream', {
        method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
        body: JSON.stringify({ sessionId, message, feedback, odsSelection }), signal: run.controller.signal,
      });
      if (activeRequestsBySession.current.get(sessionId) !== run) return;
      admitted = true;
      if (choice && odsSelection) {
        chooseOds(sessionId);
        const binding = { ...odsSelection, invalid: false as const, name: choice.name, schema: choice.schema };
        setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
          item.id === sessionId ? { ...item, odsBinding: binding } : item) }));
      }
      if (choice || selected.odsBinding) reloadHistory = true;
      await readAgentStream(response, sessionId, agentEvent => {
        if (activeRequestsBySession.current.get(sessionId) !== run) return;
        if (agentEvent.type === 'PLAN_UPDATED' && agentEvent.plan) {
          const plan = agentEvent.plan;
          setWorkspace(current => ({ ...current,
            conversations: applyPlanUpdate(current.conversations, sessionId, answer.id, plan) }));
          return;
        }
        const completed = agentEvent.type === 'COMPLETED' && agentEvent.status === 'COMPLETED';
        // 回答回执属于之前一轮的提问卡片，重新读取历史以更新原卡片。
        if (completed && feedback) reloadHistory = true;
        if (feedback && !completed && (agentEvent.type === 'ERROR' || agentEvent.type === 'COMPLETED')) {
          // 工作流受理时已消费答复；普通聊天失败后可能仍在等待同一个问题。
          reloadHistory = true;
          return;
        }
        updateMessage(sessionId, answer.id, current => applyAgentEvent(current, agentEvent),
          completed ? { pendingQuestion: agentEvent.pendingQuestion } : undefined);
        if (completed && feedback && option === undefined) {
          setDrafts(current => current[sessionId] === draft ? { ...current, [sessionId]: '' } : current);
        }
      }, run.controller.signal);
    } catch (error) {
      if (activeRequestsBySession.current.get(sessionId) === run) {
        if (error instanceof ApiError && error.status === 503) void loadConfig();
        if (admitted) {
          // 连接断开不代表 Run 结束；从历史恢复，不重发提问。
          reloadHistory = true;
          return;
        }
        if (!feedback && (error instanceof ApiError && (error.status === 409 || error.code === 'ODS_NOT_FOUND')
            || choice && !(error instanceof ApiError))) {
          if (!selected.messages.length) rejectedNewSessions.current.add(sessionId);
          setDrafts(current => ({ ...current, [sessionId]: current[sessionId] || draft }));
          chooseOds(sessionId);
          setOdsNotices(current => ({ ...current, [sessionId]: '请核对会话和 ODS 来源后再发送。输入已保留。' }));
          setOdsRevision(value => value + 1);
          setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
            item.id === sessionId ? { ...selected, unloaded: true } : item) }));
          return;
        }
        if (feedback && (!(error instanceof ApiError) || error.status === 409)) {
          setFeedbackConflicts(current => ({ ...current, [sessionId]: true }));
          reloadHistory = true;
          return;
        }
        const note = error instanceof TypeError
          ? '连接失败，请先刷新会话确认是否已接收本轮问题。'
          : error instanceof Error ? error.message : '请求失败，请检查会话状态。';
        updateMessage(sessionId, answer.id, current => finishResponse(current, 'failed', note));
      }
    } finally {
      if (activeRequestsBySession.current.get(sessionId) === run) {
        activeRequestsBySession.current.delete(sessionId);
        if (reloadHistory) setWorkspace(current => ({
          ...current, conversations: current.conversations.map(item => item.id === sessionId
            ? { ...item, unloaded: true } : item),
        }));
      }
    }
  }

  function inputKeyDown(event: KeyboardEvent<HTMLTextAreaElement>) {
    if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && !composing.current && event.keyCode !== 229) {
      event.preventDefault();
      void send();
    }
  }

  function fillExample(value: string) {
    setDrafts(current => ({ ...current, [selected.id]: value }));
    textarea.current?.focus();
  }

  const statusText = connection.state === 'ready' ? connection.config.model || '模型已配置' : connection.state === 'checking' ? '正在检查连接' : connection.state === 'unconfigured' ? '模型未配置' : '服务未连接';

  return <div className="workbench">
    {isMobile && sidebarOpen ? <button className="sidebar-scrim" type="button" aria-label="关闭会话列表" tabIndex={-1} onClick={closeSidebar} /> : null}
    <aside className={`sidebar ${sidebarOpen ? 'is-open' : ''}`} ref={sidebar} role={isMobile ? 'dialog' : undefined} aria-modal={isMobile && sidebarOpen ? true : undefined} aria-label="会话列表" aria-hidden={isMobile && !sidebarOpen ? true : undefined} inert={isMobile && !sidebarOpen} onKeyDown={sidebarKeyDown}>
      <div className="sidebar-brand"><a className="brand" href="#" onClick={event => { event.preventDefault(); startConversation(); }} aria-label="ReAct，新建对话"><AgentMark /><span>ReAct<span className="brand-dot">.</span></span></a><button className="icon-button sidebar-close" type="button" aria-label="关闭会话列表" ref={closeButton} onClick={closeSidebar}><Icon name="close" /></button></div>
      <button className="new-conversation" type="button" onClick={startConversation}><Icon name="plus" />新建对话<span className="new-shortcut" aria-hidden="true"><Icon name="message" /></span></button>
      <nav className="conversation-nav" aria-label="历史会话">
        <h2>对话记录</h2>
        {listError && <p role="alert">无法读取对话列表。<button type="button" onClick={() => setHistoryRevision(v => v + 1)}>重试</button></p>}
        {history.length ? <ul>{history.map(item => {
          const itemLast = item.messages.at(-1);
          const itemRunning = itemLast?.role === 'assistant' && itemLast.state === 'streaming';
          return <li key={item.id}><button type="button" className={`conversation-link ${item.id === selected.id ? 'is-selected' : ''}`} aria-current={item.id === selected.id ? 'page' : undefined} onClick={() => selectConversation(item)} title={item.title}><Icon name="message" /><span>{item.title}</span>{itemRunning ? <span className="activity-dot" aria-label="正在回复" /> : null}</button></li>;
        })}</ul> : !listError && <p className="history-empty">还没有对话记录。<br />发送第一条消息后，会话会显示在这里。</p>}
      </nav>
      <div className="account-controls"><span className="account-name" title={account.username}>当前账号：{account.username}</span><div><button className="text-button" onClick={() => { setSidebarOpen(false); setKnowledgeOpen(true); }}>知识库</button><button className="text-button" onClick={() => { setSidebarOpen(false); setSettingsOpen(true); }}>账号设置</button><button className="text-button" onClick={logout}>退出登录</button></div></div>
      <div className="sidebar-footer"><span className="local-indicator" />对话保存在当前账号中</div>
    </aside>

    <main className="main-panel" inert={isMobile && sidebarOpen}>
      <header className="topbar"><div className="topbar-title"><button className="icon-button menu-button" type="button" aria-label="打开会话列表" aria-expanded={sidebarOpen} ref={menuButton} onClick={() => setSidebarOpen(true)}><Icon name="menu" /></button><ConversationTitle key={selected.id} sessionId={selected.id} title={selected.title}
        canRename={!selected.unloaded && selected.messages.length > 0 && !running}
        onRenamed={(id, title) => setWorkspace(current => ({
          ...current, conversations: current.conversations.map(item => item.id === id ? { ...item, title } : item),
        }))} /></div><div className={`model-status status-${connection.state}`} role="status"><span className="connection-dot" /><span>{statusText}</span>{ready ? <span className="connected-label">已配置</span> : null}</div></header>

      <div className="chat-stage">
        <div className="chat-scroll" ref={scrollArea} onScroll={() => {
          const area = scrollArea.current;
          if (!area) return;
          followBottom.current = area.scrollHeight - area.clientHeight - area.scrollTop < 90;
          setShowJump(!followBottom.current);
        }}>
          <div className={`conversation-body ${selected.messages.length ? '' : 'is-empty'}`}>
            {feedbackConflicts[selected.id] === true && <p role="status">请核对最新对话后再回复。草稿已保留。</p>}
            {historyError && <p role="alert">{historyError} <button type="button" onClick={() => setHistoryRevision(v => v + 1)}>重试</button></p>}
            {selected.unloaded ? (!historyError && <p role="status">正在读取对话记录…</p>) : selected.messages.length ? <>
              <ConnectionNotice connection={connection} retry={() => void loadConfig()} />
              <div className="messages" aria-label="对话消息">{selected.messages.map(message => message.role === 'user'
                ? <article className="user-message" aria-label="你的消息" key={message.id}><div className="user-content">{message.content}</div></article>
                : <AssistantReply key={message.id} message={message} reviewing={pendingQuestion?.kind === 'review' && message.plan?.status === 'WAITING_USER'}>
                    {message === questionMessage && pendingQuestion && (
                      <div className="pending-options" role="group" aria-label={pendingQuestion.question}>
                        {message.state !== 'completed' && <p>{pendingQuestion.question}</p>}
                        {pendingQuestion.actions?.map(action => (
                          <button key={action} type="button" disabled={!canReply || (requiresComment(action) && !hasComment)}
                            onClick={() => void send(undefined, undefined, action)}>
                            <span>{actionLabels[action]}</span><Icon name="chevron" />
                          </button>
                        ))}
                        {[...new Set(pendingQuestion.options)].map(option => (
                          <button key={option} type="button" disabled={!canReply} onClick={() => void send(undefined, option)}>
                            <span>{option}</span><Icon name="chevron" />
                          </button>
                        ))}
                      </div>
                    )}
                  </AssistantReply>)}</div>
            </> : <div className="welcome">
              <div className="welcome-heading"><AgentMark /><h2>从一个问题开始</h2><p>流式阅读回答，按需展开工具调用。<br className="desktop-break" />可以从一次计算或时间查询开始。</p></div>
              <ConnectionNotice connection={connection} retry={() => void loadConfig()} />
              <div className="examples"><p>{ready ? '试着问问' : '连接后，可以试试'}</p><button type="button" onClick={() => fillExample('请帮我计算 128 × 36。')}><span>帮我计算 128 × 36</span><Icon name="chevron" /></button><button type="button" onClick={() => fillExample('上海现在是几点？请使用 Asia/Shanghai 时区。')}><span>上海现在是几点？</span><Icon name="chevron" /></button></div>
            </div>}
          </div>
        </div>
        {showJump && selected.messages.length > 0 ? <button className="jump-button" type="button" onClick={() => { followBottom.current = true; scrollArea.current?.scrollTo({ top: scrollArea.current.scrollHeight, behavior: 'instant' }); setShowJump(false); }}><Icon name="down" />回到最新消息</button> : null}
      </div>

      <div className="composer-region">
        {odsNotices[selected.id] && <p className="ods-notice" role="alert">{odsNotices[selected.id]}</p>}
        {pendingSource && <p className="ods-notice" role="status">发送后绑定此来源。查询结果会发送给当前模型并保留在会话历史中。</p>}
        <form className={`composer ${running ? 'is-running' : ''}`} onSubmit={event => void send(event)}><label className="sr-only" htmlFor="message-input">发送给 Agent 的消息</label><textarea id="message-input" ref={textarea} rows={1} value={draft} maxLength={16000} disabled={freeTextBlocked} onChange={event => setDrafts(current => ({ ...current, [selected.id]: event.target.value }))} onKeyDown={inputKeyDown} onCompositionStart={() => { composing.current = true; }} onCompositionEnd={() => { composing.current = false; }} placeholder={freeTextBlocked ? '请从上方选项中选择回答…' : ready ? '输入消息，让 Agent 帮你解决问题…' : '先写下你的问题，连接模型后即可发送…'} aria-describedby="composer-help" /><div className="composer-toolbar">
          <OdsSourcePicker key={selected.id} binding={selected.odsBinding} pending={pendingSource}
            disabled={Boolean(running || selected.unloaded || pendingQuestion)} revision={odsRevision}
            onSelect={source => chooseOds(selected.id, source)} onOpenSettings={() => setSettingsOpen(true)}
            onNewSession={source => {
              const fresh = newConversation();
              chooseOds(fresh.id, source);
              selectConversation(fresh);
            }} />
          <span className="composer-hint">{draft.length > 14000 ? `${draft.length} / 16000` : running ? 'Agent 正在回复' : freeTextBlocked ? '请直接点击上方选项按钮回答' : hasActions ? '输入意见后选择审阅动作，或直接选择操作' : 'Enter 发送 · Shift + Enter 换行'}</span><button className="send-button" type="submit" disabled={!canSend} aria-label="发送消息" title="发送消息"><Icon name="arrow" /></button></div></form><p id="composer-help" className="composer-footnote">{ready ? '回答由模型生成，请核实重要信息。' : '模型连接就绪后，发送功能将自动启用。'}</p></div>
    </main>
    {settingsOpen ? <RepositorySettings onOdsChanged={refreshOds} onClose={() => setSettingsOpen(false)} onOpenConversation={(id, title) => {
      setSettingsOpen(false);
      selectConversation({ id, title, messages: [], unloaded: true });
      setHistoryRevision(value => value + 1);
    }} /> : null}
    {knowledgeOpen ? <KnowledgeBaseManager onClose={() => setKnowledgeOpen(false)} /> : null}
  </div>;
}
