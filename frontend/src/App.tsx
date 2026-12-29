import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent, KeyboardEvent, ReactNode } from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { parseAgentConfig } from './config';
import { normalizeIframeBlocks, ReplyCodeBlock, ReplyMarkdownContext } from './ReplyCodeBlock';
import { ReasoningBlock } from './ReasoningBlock';
import { CompressionNotice } from './CompressionNotice';
import { TraceGroup, groupMessageParts } from './TraceGroup';
import { collectWorkflows, WorkflowCard, type WorkflowTrace } from './WorkflowCard';
import { applyAgentEvent, finishResponse, updateResponse } from './conversation';
import {
  ArrowDown, ArrowRight, ArrowUp, ArrowUpRight, BookOpen, Check, ChevronRight, CircleAlert, Copy,
  Loader2, LogOut, Menu, Plus, RefreshCw, Settings, Wrench, X,
} from 'lucide-react';
import { AgentMark, Brand } from './Icons';
import { AlertBanner } from './components/ui/AlertBanner';
import { Badge } from './components/ui/Badge';
import { Button } from './components/ui/Button';
import { cn } from './components/ui/cn';
import { fetchHistory, fetchRecent, mergeHistory, mergeRecent } from './history';
import { readAgentStream } from './stream';
import type { AgentConfig, AssistantMessage, BranchChoice, Conversation, MessagePart, WorkflowAction } from './types';
import { ApiError, apiFetch, apiJson } from './api';
import type { Account } from './api';
import RepositorySettings from './RepositorySettings';
import GitBranchPicker from './GitBranchPicker';
import OdsSourcePicker from './OdsSourcePicker';
import type { OdsChoice } from './OdsSourcePicker';
import KnowledgeBaseManager from './KnowledgeBaseManager';
import ConversationHistory from './ConversationHistory';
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
  const memoryWrite = tool.name === 'memory_upsert' || tool.name === 'memory_delete' || tool.name === 'memory';
  const conflict = memoryWrite && tool.result !== null && memoryConflict(tool.result);
  const state = conflict ? 'error' : part.state;
  const name = tool.name === 'calculate' ? '计算'
    : ['current_time', 'currentTime'].includes(tool.name) ? '查询时间'
    : tool.name === 'run_python' ? '执行 Python'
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
  const waiting = state === 'running' || state === 'pending';
  return <details open={tool.name === 'ask_user' && state === 'pending' ? true : undefined}>
    <summary className="trace-summary">
      {waiting ? <Loader2 className="animate-spin" /> : <Wrench />}
      <span className="wrap-anywhere">{name}</span>
      <span className={cn('flex shrink-0 items-center gap-1 text-xs font-normal text-zinc-500',
        state === 'success' && 'text-emerald-700', state === 'error' && 'text-red-700')}>
        {state === 'success' ? <Check className="size-3.5" /> : !waiting && <CircleAlert className="size-3.5" />}
        {stateLabel}
      </span>
      {tool.durationMs !== null && <span className="font-mono text-xs font-normal whitespace-nowrap text-zinc-500 tabular-nums">{tool.durationMs} ms</span>}
      <ChevronRight />
    </summary>
    <div className="tool-details mt-1 mb-3 divide-y divide-zinc-100 overflow-hidden rounded-xl border border-zinc-200 bg-white">
      <div className="bg-zinc-50 px-3.5 py-2 font-mono text-xs wrap-anywhere">{tool.name}</div>
      <div className="p-3.5">
        <h3>调用参数</h3>
        <pre>{pretty(tool.arguments)}</pre>
      </div>
      <div className="p-3.5">
        {tool.result !== null
          ? <><h3>执行结果</h3><pre className={tool.error || conflict ? 'text-red-700' : ''}>{pretty(tool.result)}</pre></>
          : <p className="text-[13px] text-zinc-500">{waiting ? '正在等待工具返回结果…' : state === 'unknown' ? '尚未收到工具回执。刷新会话可查看已保存的结果。' : '本次调用未返回结果。'}</p>}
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
    {conflict && <AlertBanner tone="warning" className="mt-2">记忆已变化，请重新查询后再申请</AlertBanner>}
    {tool.name === 'run_python' && state === 'success' && !tool.error && tool.result
      ? <SandboxFiles result={tool.result} /> : null}
  </>;
}

const markdownPlugins = [remarkGfm];
const markdownComponents = {
  pre: ReplyCodeBlock,
  a: ({ href, children }: React.ComponentProps<'a'>) => href
    ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
  img: ({ alt }: React.ComponentProps<'img'>) => <span className="text-zinc-500">{alt ? `[图片：${alt}]` : '[图片]'}</span>,
  table: ({ children }: React.ComponentProps<'table'>) => (
    <div className="markdown-table" role="region" aria-label="回复表格" tabIndex={0}>
      <table>{children}</table>
    </div>
  ),
};

export const AssistantReply = memo(function AssistantReply({ message, workflows = collectWorkflows([message]), children }: {
  message: AssistantMessage; workflows?: Map<string, WorkflowTrace>; children?: ReactNode;
}) {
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
  const showingProgress = message.parts.some(part =>
    (part.kind === 'workflow' && part.node.status === 'RUNNING')
    || (part.kind === 'compression' && part.compression.status === 'RUNNING'));
  return <article aria-label="Agent 回复">
    <div className="mb-2.5 flex items-center gap-2 font-semibold">
      <span className="grid size-7 place-items-center rounded-lg bg-zinc-900 text-white"><AgentMark className="size-5" /></span>
      Agent
    </div>
    <div className="space-y-3">
      {groupMessageParts(message.parts).map(block => {
        if (block.kind === 'compression') {
          return <CompressionNotice key={block.key} compression={block.part.compression} />;
        }
        if (block.kind === 'workflow') {
          return <WorkflowCard key={block.key} messageId={message.id} trace={workflows.get(block.instanceId)!}
            renderTool={part => <><ToolCall part={part} /><ToolCallAttachments part={part} /></>} />;
        }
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
        return <div key={block.key}>
          <TraceGroup items={block.items} active={active} hasPendingAskUser={hasPendingAskUser}>
            {block.items.map((item, itemIndex) => item.kind === 'tool'
              ? <ToolCall key={`tool-${item.iteration}-${item.tool.id}`} part={item} />
              : <ReasoningBlock key={`reasoning-${item.iteration}-${itemIndex}`} part={item} active={active && itemIndex === block.items.length - 1} />)}
          </TraceGroup>
          {block.items.map(item => item.kind === 'tool'
            ? <ToolCallAttachments key={`attach-${item.iteration}-${item.tool.id}`} part={item} /> : null)}
        </div>;
      })}
      {message.state === 'streaming' && !showingProgress && <div className="flex items-center gap-2 text-[13px] text-zinc-500" role="status">
        <Loader2 className="size-3.5 animate-spin" />{waitingLabel}
      </div>}
      {message.note && <AlertBanner tone={message.state === 'failed' ? 'error' : 'warning'}>{message.note}</AlertBanner>}
      {children}
      {text && message.state !== 'streaming' && <div className="-ml-2 flex items-center gap-2">
        <Button variant="ghost" size="sm" onClick={() => void copy()} aria-label={copyState === 'copied' ? '回复已复制' : '复制回复'}>
          {copyState === 'copied' ? <><Check className="size-3.5" />已复制</> : <><Copy className="size-3.5" />复制</>}
        </Button>
        {copyState === 'failed' && <AlertBanner tone="error">复制失败，请选择文本手动复制。</AlertBanner>}
      </div>}
    </div>
  </article>;
});

function ConnectionNotice({ connection, retry }: { connection: Connection; retry: () => void }) {
  if (connection.state === 'ready') return null;
  if (connection.state === 'checking') return <div className="flex items-center justify-center gap-2 text-zinc-500" role="status">
    <Loader2 className="animate-spin" />正在检查模型连接…
  </div>;
  return <AlertBanner tone={connection.state === 'offline' ? 'error' : 'warning'} className="p-4 text-left">
    <h2 className="mb-1 text-sm font-semibold">{connection.state === 'offline' ? '暂时无法连接后端服务' : '连接模型后，即可开始对话'}</h2>
    {connection.state === 'offline' ? <p>{connection.message}启动后端服务后，重新检查连接。</p> : <>
      <p>请补全后端模型配置，然后重启服务。</p>
      <div className="my-2 flex flex-wrap gap-1.5">
        {connection.config.missing.map(variable => <code className="rounded bg-white/80 px-1.5 text-xs" key={variable}>{variable}</code>)}
      </div>
      <p>密钥仅在服务端配置，不会在浏览器中保存。</p>
    </>}
    <Button variant="secondary" size="sm" className="mt-3" onClick={retry}><RefreshCw className="size-3.5" />重新检查连接</Button>
  </AlertBanner>;
}

export default function App({ account, onLogout }: { account: Account; onLogout: () => void }) {
  const [settingsTab, setSettingsTab] = useState<'repository' | 'ods' | null>(null);
  const [odsRevision, setOdsRevision] = useState(0);
  // 尚未加载的会话没有记录。undefined 表示没有可选项，null 表示已取消选择。
  const [pendingOds, setPendingOds] = useState<Record<string, OdsChoice | null | undefined>>({});
  const [pendingGitBranch, setPendingGitBranch] = useState<Record<string, BranchChoice | undefined>>({});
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
  const [isMobile, setIsMobile] = useState(() => window.matchMedia('(width < 48rem)').matches);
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
  const workflows = useMemo(() => collectWorkflows(selected.messages), [selected.messages]);
  const isNewConversation = !selected.unloaded && selected.messages.length === 0;
  const loadingDefaultOds = isNewConversation && !selected.odsBinding && !Object.hasOwn(pendingOds, selected.id);
  const pendingSource = selected.odsBinding ? undefined : pendingOds[selected.id] ?? undefined;
  const pendingBranch = selected.gitBranch ? undefined : pendingGitBranch[selected.id];
  const gitBranch = selected.gitBranch ?? pendingBranch;
  const draft = Object.hasOwn(drafts, selected.id) ? drafts[selected.id] : '';
  const lastMessage = selected.messages.at(-1);
  const running = lastMessage?.role === 'assistant' && lastMessage.state === 'streaming';
  const ready = connection.state === 'ready';
  const pendingQuestion = selected.unloaded ? undefined : selected.pendingQuestion;
  const canReply = ready && !selected.unloaded && !running;
  const hasActions = Boolean(pendingQuestion?.actions?.length);
  const freeTextBlocked = pendingQuestion?.allowFreeText === false;
  const hasComment = draft.trim().length > 0 && draft.length <= 16000;
  const canSend = canReply && !loadingDefaultOds && hasComment && !hasActions && !freeTextBlocked;
  const questionMessage = pendingQuestion?.options.length || hasActions
    ? [...selected.messages].reverse().find(message => message.role === 'assistant' && message.state !== 'streaming')
    : undefined;
  const history = workspace.conversations.filter(item => item.unloaded || item.messages.length > 0);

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

  // 其他页面可能已首次绑定会话。同步分支和来源，保留本地草稿和刚接收的流式回复。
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
        if (controller.signal.aborted || activeRequestsBySession.current.has(id)) return;
        setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
          item.id === id ? { ...item, odsBinding: snapshot.odsBinding ?? item.odsBinding, gitBranch: snapshot.gitBranch ?? item.gitBranch } : item) }));
        if (snapshot.odsBinding) setPendingOds(current => ({ ...current, [id]: undefined }));
        if (snapshot.gitBranch) setPendingGitBranch(current => ({ ...current, [id]: undefined }));
      } catch {
        if (!controller.signal.aborted) {
          setOdsNotices(current => ({ ...current, [id]: '暂时无法同步会话的上游数据源，请刷新后核对。' }));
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
    const query = window.matchMedia('(width < 48rem)');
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
      setSettingsTab(null);
      setKnowledgeOpen(false);
      selectConversation(conversationFromPath());
    }
    window.addEventListener('popstate', restoreConversation);
    return () => window.removeEventListener('popstate', restoreConversation);
  }, [selectConversation]);

  function chooseOds(id: string, source?: OdsChoice | null) {
    setPendingOds(current => ({ ...current, [id]: source }));
    setOdsNotices(current => ({ ...current, [id]: '' }));
  }

  function refreshOds(sources: OdsChoice[]) {
    setOdsRevision(value => value + 1);
    setPendingOds(current => {
      const pending: Record<string, OdsChoice | null> = {};
      for (const [sessionId, choice] of Object.entries(current)) {
        if (choice === undefined) continue;
        const source = choice && sources.find(item => item.id === choice.id && item.scopeVersion === choice.scopeVersion);
        if (source) {
          const { id, name, schema, scopeVersion } = source;
          pending[sessionId] = { id, name, schema, scopeVersion };
        } else pending[sessionId] = null;
      }
      return pending;
    });
    setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
      item.odsBinding && !activeRequestsBySession.current.has(item.id) ? { ...item, unloaded: true } : item) }));
    setHistoryRevision(value => value + 1);
  }

  function startConversation() {
    const empty = workspace.conversations.find(item => !item.unloaded && item.messages.length === 0
      && !drafts[item.id] && pendingOds[item.id] === undefined && !pendingGitBranch[item.id]);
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
    const feedback = pendingQuestion
      ? { toolCallId: pendingQuestion.toolCallId, action }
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
        body: JSON.stringify({ sessionId, message, feedback, odsSelection, gitBranch }), signal: run.controller.signal,
      });
      if (activeRequestsBySession.current.get(sessionId) !== run) return;
      admitted = true;
      if (choice && odsSelection) {
        chooseOds(sessionId);
        const binding = { ...odsSelection, invalid: false as const, name: choice.name, schema: choice.schema };
        setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
          item.id === sessionId ? { ...item, odsBinding: binding } : item) }));
      }
      if (pendingBranch) {
        setPendingGitBranch(current => ({ ...current, [sessionId]: undefined }));
        setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
          item.id === sessionId ? { ...item, gitBranch: pendingBranch } : item) }));
      } else if (!selected.messages.length) {
        // 默认分支由服务端按账号仓库锁定，受理后即可从列表读取，无需等待回复结束。
        setHistoryRevision(value => value + 1);
      }
      if (choice || selected.odsBinding) reloadHistory = true;
      await readAgentStream(response, sessionId, agentEvent => {
        if (activeRequestsBySession.current.get(sessionId) !== run) return;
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
        if (error instanceof ApiError && (error.code === 'REPOSITORY_MISMATCH' || error.code === 'GIT_BRANCH_CONFLICT')) {
          setDrafts(current => ({ ...current, [sessionId]: current[sessionId] || draft }));
          setOdsNotices(current => ({ ...current, [sessionId]: error.message }));
          setWorkspace(current => ({ ...current, conversations: current.conversations.map(item =>
            item.id === sessionId ? { ...selected, unloaded: error.code === 'GIT_BRANCH_CONFLICT' } : item) }));
          return;
        }
        if (!feedback && (error instanceof ApiError && (error.status === 409 || error.code === 'ODS_NOT_FOUND')
            || choice && !(error instanceof ApiError))) {
          if (!selected.messages.length) rejectedNewSessions.current.add(sessionId);
          setDrafts(current => ({ ...current, [sessionId]: current[sessionId] || draft }));
          chooseOds(sessionId);
          setOdsNotices(current => ({ ...current, [sessionId]: '请核对会话和上游数据源后再发送。输入已保留。' }));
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

  const hint = draft.length > 14000 ? `${draft.length} / 16000` : running ? 'Agent 正在回复'
    : freeTextBlocked ? '请直接点击上方选项按钮回答' : hasActions ? '输入意见后选择审阅动作，或直接选择操作'
    : 'Enter 发送 · Shift + Enter 换行';

  function closeDialog() {
    if (isMobile && settingsTab !== 'ods') requestAnimationFrame(() => menuButton.current?.focus());
    setSettingsTab(null);
    setKnowledgeOpen(false);
  }

  return <div className="flex h-dvh overflow-hidden bg-white">
    {isMobile && sidebarOpen &&
      <button className="fixed inset-0 z-20 bg-zinc-950/25" type="button" aria-label="关闭会话列表" tabIndex={-1} onClick={closeSidebar} />}
    <aside ref={sidebar} role={isMobile ? 'dialog' : undefined} aria-modal={isMobile && sidebarOpen || undefined}
      aria-label="会话列表" aria-hidden={isMobile && !sidebarOpen || undefined} inert={isMobile && !sidebarOpen} onKeyDown={sidebarKeyDown}
      className={cn('flex w-[260px] max-w-[85vw] shrink-0 flex-col overflow-y-auto border-r border-zinc-200 bg-zinc-50',
        'max-md:fixed max-md:inset-y-0 max-md:left-0 max-md:z-30 max-md:transition-transform max-md:duration-150',
        !sidebarOpen && 'max-md:-translate-x-full')}>
      <div className="flex items-center justify-between px-5 pt-5 pb-6">
        <a className="inline-flex rounded-xl" href="#" onClick={event => { event.preventDefault(); startConversation(); }}
          aria-label="ReAct，新建对话"><Brand /></a>
        <Button className="md:hidden" variant="ghost" size="icon" aria-label="关闭会话列表" ref={closeButton} onClick={closeSidebar}><X /></Button>
      </div>
      <div className="px-4">
        <Button className="w-full" variant="secondary" onClick={startConversation}><Plus />新建对话</Button>
      </div>
      <nav className="mt-7 flex min-h-32 flex-1 flex-col px-3" aria-label="历史会话">
        <h2 className="mb-2 px-2.5 text-[11px] font-medium tracking-wider text-zinc-500">对话记录</h2>
        {listError && <AlertBanner tone="error">无法读取对话列表。
          <Button size="sm" variant="secondary" onClick={() => setHistoryRevision(v => v + 1)}>重试</Button>
        </AlertBanner>}
        {history.length ? <ConversationHistory conversations={history} selectedId={selected.id} onSelect={selectConversation} />
          : !listError && <p className="px-2.5 text-xs leading-5 text-zinc-500">发送第一条消息后，会话会显示在这里。</p>}
      </nav>
      <div className="space-y-1 border-t border-zinc-200 p-3">
        <div className="mb-3 flex items-center gap-2.5 px-2 pt-1.5">
          <span className="grid size-8 shrink-0 place-items-center rounded-full bg-zinc-200 font-semibold uppercase text-zinc-700" aria-hidden="true">
            {account.username.slice(0, 1)}
          </span>
          <span className="truncate font-medium" title={account.username}><span className="sr-only">当前账号：</span>{account.username}</span>
        </div>
        <Button variant="ghost" size="sm" className="w-full justify-start gap-3 text-[13px]"
          onClick={() => { setSidebarOpen(false); setKnowledgeOpen(true); }}><BookOpen />知识库</Button>
        <Button variant="ghost" size="sm" className="w-full justify-start gap-3 text-[13px]"
          onClick={() => { setSidebarOpen(false); setSettingsTab('repository'); }}><Settings />账号设置</Button>
        <Button variant="ghost" size="sm" className="w-full justify-start gap-3 text-[13px]" onClick={logout}><LogOut />退出登录</Button>
      </div>
    </aside>

    <main className="flex min-w-0 flex-1 flex-col" inert={isMobile && sidebarOpen}>
      <header className="flex min-h-14 shrink-0 items-center justify-between gap-3 border-b border-zinc-100 bg-white/90 px-4 py-2.5 backdrop-blur sm:px-6">
        <div className="flex min-w-0 flex-1 items-center gap-2">
          <Button className="-ml-1 md:hidden" variant="ghost" size="icon" aria-label="打开会话列表"
            aria-expanded={sidebarOpen} ref={menuButton} onClick={() => setSidebarOpen(true)}><Menu className="size-5" /></Button>
          <ConversationTitle key={selected.id} sessionId={selected.id} title={selected.title}
            canRename={!selected.unloaded && selected.messages.length > 0 && !running}
            onRenamed={(id, title) => setWorkspace(current => ({
              ...current, conversations: current.conversations.map(item => item.id === id ? { ...item, title } : item),
            }))} />
        </div>
        <Badge className="max-w-[44%] bg-white px-2.5 py-1 max-sm:[header:has(form)_&]:hidden" role="status" title={statusText}>
          <span className={cn('size-1.5 shrink-0 rounded-full', ready ? 'bg-emerald-500' :
            connection.state === 'unconfigured' ? 'bg-amber-500' : 'bg-zinc-400')} />
          <span className="truncate">{statusText}</span>
          {ready && <span className="hidden border-l border-zinc-200 pl-1.5 text-emerald-700 sm:inline">已配置</span>}
        </Badge>
      </header>

      <div className="relative min-h-0 flex-1">
        <div className="h-full overflow-y-auto overscroll-contain" ref={scrollArea} onScroll={() => {
          const area = scrollArea.current;
          if (!area) return;
          followBottom.current = area.scrollHeight - area.clientHeight - area.scrollTop < 90;
          setShowJump(!followBottom.current);
        }}>
          <div className="mx-auto flex min-h-full max-w-3xl flex-col gap-5 px-4 py-6 sm:px-6">
            {feedbackConflicts[selected.id] === true && <AlertBanner tone="warning">请核对最新对话后再回复。草稿已保留。</AlertBanner>}
            {historyError && <AlertBanner tone="error">
              {historyError} <Button variant="secondary" size="sm" onClick={() => setHistoryRevision(v => v + 1)}>重试</Button>
            </AlertBanner>}
            {selected.unloaded ? (!historyError && <div className="flex items-center gap-2 text-zinc-500" role="status">
              <Loader2 className="animate-spin" />正在读取对话记录…
            </div>) : selected.messages.length ? <>
              <ConnectionNotice connection={connection} retry={() => void loadConfig()} />
              <div className="space-y-7" aria-label="对话消息">
                {selected.messages.map(message => message.role === 'user'
                  ? <article className="flex justify-end" aria-label="你的消息" key={message.id}>
                      <div className="max-w-[85%] rounded-2xl rounded-br-sm bg-zinc-100 px-4 py-2.5 leading-relaxed wrap-anywhere whitespace-pre-wrap">{message.content}</div>
                    </article>
                  : <AssistantReply key={message.id} message={message}
                      workflows={message.parts.some(part => part.kind === 'workflow') ? workflows : undefined}>
                      {message === questionMessage && pendingQuestion && (
                        <div className="mt-3 flex flex-wrap gap-2" role="group" aria-label={pendingQuestion.question}>
                          {message.state !== 'completed' && <p className="basis-full wrap-anywhere">{pendingQuestion.question}</p>}
                          {pendingQuestion.actions?.map(action => (
                            <Button key={action} variant={action === 'commit' ? 'primary' : 'secondary'}
                              disabled={!canReply || (requiresComment(action) && !hasComment)}
                              onClick={() => void send(undefined, undefined, action)}>
                              {actionLabels[action]}<ArrowRight className="size-3.5" />
                            </Button>
                          ))}
                          {[...new Set(pendingQuestion.options)].map(option => (
                            <Button variant="secondary" className="h-auto min-h-9 max-w-full py-2 text-left whitespace-normal"
                              key={option} disabled={!canReply} onClick={() => void send(undefined, option)}>
                              <span className="wrap-anywhere">{option}</span><ArrowRight className="size-3.5" />
                            </Button>
                          ))}
                        </div>
                      )}
                    </AssistantReply>)}
              </div>
            </> : <div className="m-auto w-full max-w-xl space-y-6">
              <div className="text-center">
                <span className="mx-auto mb-4 grid size-12 place-items-center rounded-2xl bg-zinc-900 text-white shadow-xs">
                  <AgentMark className="size-9" />
                </span>
                <h2 className="text-xl font-semibold tracking-tight">从一个问题开始</h2>
                <p className="mt-2 leading-relaxed text-zinc-500">实时查看回答，随时展开思考过程和工具调用。</p>
              </div>
              <ConnectionNotice connection={connection} retry={() => void loadConfig()} />
              <div className="grid gap-3 sm:grid-cols-2">
                <button className="prompt-card" type="button" onClick={() => fillExample('请帮我计算 128 × 36。')}>
                  帮我计算 128 × 36<ArrowUpRight />
                </button>
                <button className="prompt-card" type="button" onClick={() => fillExample('上海现在是几点？请使用 Asia/Shanghai 时区。')}>
                  上海现在是几点？<ArrowUpRight />
                </button>
              </div>
            </div>}
          </div>
        </div>
        {showJump && selected.messages.length > 0 &&
          <Button variant="secondary" size="sm" className="absolute bottom-3 left-1/2 -translate-x-1/2 rounded-full shadow-sm"
            onClick={() => { followBottom.current = true; scrollArea.current?.scrollTo({ top: scrollArea.current.scrollHeight, behavior: 'instant' }); setShowJump(false); }}>
            <ArrowDown className="size-3.5" />回到最新消息
          </Button>}
      </div>

      <div className="mx-auto w-full max-w-3xl space-y-2 px-4 pt-2 pb-4 sm:px-6">
        {odsNotices[selected.id] && <AlertBanner tone="error">{odsNotices[selected.id]}</AlertBanner>}
        {pendingSource && <AlertBanner>发送后，本会话将绑定此上游数据源。查询结果会发送给当前模型并保留在会话历史中。</AlertBanner>}
        <form className="rounded-2xl border border-zinc-200 bg-white p-3 shadow-xs transition-shadow focus-within:border-zinc-400 focus-within:ring-2 focus-within:ring-zinc-900/5"
          onSubmit={event => void send(event)}>
          <label className="sr-only" htmlFor="message-input">发送给 Agent 的消息</label>
          <textarea id="message-input" ref={textarea} rows={1} value={draft} maxLength={16000} disabled={freeTextBlocked}
            className="block max-h-[25dvh] min-h-8 w-full resize-none px-1 pt-1 text-sm leading-relaxed outline-none placeholder:text-zinc-500 focus-visible:ring-0"
            onChange={event => setDrafts(current => ({ ...current, [selected.id]: event.target.value }))}
            onKeyDown={inputKeyDown} onCompositionStart={() => { composing.current = true; }} onCompositionEnd={() => { composing.current = false; }}
            placeholder={freeTextBlocked ? '请从上方选项中选择回答…' : ready ? '输入消息，让 Agent 帮你解决问题…' : '先写下你的问题，连接模型后即可发送…'}
            aria-describedby="composer-help" />
          <div className="mt-3 flex items-center gap-2 sm:gap-3">
            <OdsSourcePicker key={selected.id} binding={selected.odsBinding} pending={pendingSource} autoSelectFirst={loadingDefaultOds}
              disabled={Boolean(running || selected.unloaded || pendingQuestion)} revision={odsRevision}
              onSelect={source => chooseOds(selected.id, source)} onOpenSettings={() => setSettingsTab('ods')}
              onNewSession={source => {
                const fresh = newConversation();
                chooseOds(fresh.id, source);
                selectConversation(fresh);
              }} />
            <GitBranchPicker key={'git-' + selected.id} binding={selected.gitBranch} pending={pendingBranch}
              locked={Boolean(selected.gitBranch || selected.messages.length > 0)}
              disabled={Boolean(running || selected.unloaded || hasActions)}
              onSelect={choice => setPendingGitBranch(current => ({ ...current, [selected.id]: choice }))}
              onOpenSettings={() => setSettingsTab('repository')} />
            <span className={cn('ml-auto shrink-0 text-[11px] text-zinc-500 tabular-nums', draft.length <= 14000 && 'max-sm:hidden')}>{hint}</span>
            <Button className="max-sm:ml-auto" size="icon" type="submit" disabled={!canSend} aria-label="发送消息" title="发送消息">
              <ArrowUp className="size-5" />
            </Button>
          </div>
        </form>
        <p id="composer-help" className="text-center text-[11px] text-zinc-500">
          {hasActions && draft.length <= 14000 && <span className="block text-zinc-600 sm:hidden">{hint}</span>}
          {ready ? '回答由模型生成，请核实重要信息。' : '模型连接就绪后，发送功能将自动启用。'}
        </p>
      </div>
    </main>
    {settingsTab && <RepositorySettings initialTab={settingsTab} isMobile={isMobile} onOdsChanged={refreshOds}
      onClose={closeDialog} onOpenConversation={(id, title) => {
        setSettingsTab(null);
        selectConversation({ id, title, messages: [], unloaded: true });
        setHistoryRevision(value => value + 1);
      }} />}
    {knowledgeOpen && <KnowledgeBaseManager onClose={closeDialog} />}
  </div>;
}
