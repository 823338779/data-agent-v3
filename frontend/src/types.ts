/** SSE 和历史详情共用的工具调用格式。 */
export interface AgentToolCall {
  /** 模型分配的调用 ID，在发起调用的助手消息内唯一。 */
  id: string;
  /** 注册工具名，对应发给模型的工具定义。 */
  name: string;
  /** 模型原样返回的 JSON 参数字符串。 */
  arguments: string;
  /** 工具回执中的公开结果，等待回执时为 null。 */
  result: string | null;
  /** 已收到的回执是否报告工具错误。 */
  error: boolean;
  /** 工具耗时（毫秒），开始事件中为 null。 */
  durationMs: number | null;
  /** 工作流内的一次节点访问，跨轮恢复时不变。 */
  visitId?: string;
}

export const workflowNodeStatuses = [
  'RUNNING', 'WAITING', 'COMPLETED', 'STOPPED', 'FAILED', 'ITERATION_LIMIT', 'INTERRUPTED', 'RECORDED',
] as const;

export interface WorkflowNodeProgress {
  instanceId: string;
  workflowName: string;
  nodeId: string;
  visitId: string;
  status: typeof workflowNodeStatuses[number];
  output: string | null;
}

export const compressionStatuses = ['RUNNING', 'COMPLETED', 'FAILED', 'INTERRUPTED'] as const;

export interface ContextCompression {
  status: typeof compressionStatuses[number];
  visitId: string | null;
  messageCount: number;
  tokensBefore: number;
  tokensAfter: number | null;
  durationMs: number | null;
}

export interface PendingQuestion {
  toolCallId: string;
  question: string;
  options: string[];
  kind?: 'review' | 'lookup' | 'startWorkflow' | null;
  actions?: WorkflowAction[];
  allowFreeText?: boolean;
}

export type WorkflowAction = 'commit' | 'keepDraft' | 'revise' | 'changeSpec' | 'lookupCommit' | 'confirmWorkflow' | 'cancelWorkflow';

/** 一次提问的 SSE 事件，字段名与服务端 JSON 一致。 */
export interface AgentEvent {
  /** 与 SSE event 行相同的事件类型。 */
  type: 'STARTED' | 'MODEL_STARTED' | 'REASONING_DELTA' | 'TEXT_DELTA' | 'MODEL_COMPLETED'
    | 'TOOL_STARTED' | 'TOOL_COMPLETED' | 'TOOL_SKIPPED' | 'WORKFLOW_NODE' | 'CONTEXT_COMPRESSION' | 'COMPLETED' | 'ERROR';
  node?: WorkflowNodeProgress;
  compression?: ContextCompression;
  /** 发起此次请求的会话，用于校验事件归属。 */
  sessionId: string;
  /** 模型调用轮次从 1 开始，STARTED 为 0。 */
  iteration: number;
  /** 随事件携带的增量正文、完整正文或公开错误说明。 */
  text: string | null;
  /** 工具开始或完成事件携带的请求与回执。 */
  tool: AgentToolCall | null;
  /** 整次运行的终态，过程事件中为 null。 */
  status: 'COMPLETED' | 'ITERATION_LIMIT' | 'FAILED' | 'CANCELLED' | null;
  pendingQuestion?: PendingQuestion | null;
  pendingToolCallId?: string | null;
}

/** 配置接口返回的公开模型设置。 */
export interface AgentConfig {
  /** 服务端是否已配置可调用的模型。 */
  configured: boolean;
  /** 提供方的模型名称，未配置时为 null。 */
  model: string | null;
  /** 模型配置尚缺的环境变量名。 */
  missing: string[];
}

/** running 来自实时开始事件，pending 来自活动运行快照，unknown 表示缺少回执，当前无法确认工具结果。 */
type ToolCallState = 'running' | 'pending' | 'success' | 'error' | 'unknown' | 'skipped';

/** 一次模型迭代产生的思考过程、正文或单个工具调用，iteration 用于区分跨轮复用的调用 ID。 */
export type MessagePart =
  | { kind: 'reasoning'; iteration: number; text: string }
  | { kind: 'text'; iteration: number; text: string }
  | { kind: 'workflow'; iteration: number; node: WorkflowNodeProgress }
  | { kind: 'compression'; iteration: number; compression: ContextCompression }
  | { kind: 'tool'; iteration: number; tool: AgentToolCall; state: ToolCallState };

/** 界面中的一条完整助手回复，可包含多次模型调用的正文和工具卡片。 */
export interface AssistantMessage {
  /** 此回复在会话内的消息标识。 */
  id: string;
  /** 区分助手回复与用户提问的标记。 */
  role: 'assistant';
  /** 按出现顺序展示的正文和工具卡片。 */
  parts: MessagePart[];
  /** 整条回复的生命周期，可独立于各工具的回执状态结束。 */
  state: 'streaming' | 'completed' | 'failed' | 'stopped' | 'limit';
  /** 流式回复正在等待首个事件、思考、生成正文或处理工具。 */
  phase: 'starting' | 'reasoning' | 'model' | 'tool';
  /** 停止、失败或达到迭代上限时的公开说明。 */
  note: string | null;
}

/** 聊天界面中用户提交的一次提问。 */
export interface UserMessage {
  /** 这条提问的消息标识。 */
  id: string;
  /** 用于辨识用户消息的标记。 */
  role: 'user';
  /** 发送给模型的用户原文。 */
  content: string;
}

/** 前端工作区中的会话，对应历史详情响应。 */
export type OdsSelection = { dataSourceId: string; scopeVersion: number };
export type OdsBinding = { invalid: true } | (OdsSelection & { invalid: false; name: string; schema: string });

export type BranchChoice = { repositoryName: string; branchName: string };

export interface Conversation {
  gitBranch?: BranchChoice;
  odsBinding?: OdsBinding;
  /** 仅从最近列表获知该会话时为 true，选中后再拉取详情。 */
  unloaded?: boolean;
  /** 历史详情的会话 ID，与请求中的 sessionId 对应。 */
  id: string;
  /** 在历史列表和会话标题栏使用的标题。 */
  title: string;
  /** 按时间排序的提问和助手回复。 */
  messages: (UserMessage | AssistantMessage)[];
  pendingQuestion?: PendingQuestion | null;
}

export type SandboxFile = { name: string; sizeBytes: number; downloadUrl: string };
