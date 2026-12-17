import { planStatuses, todoStatuses } from './types';
import type { AgentEvent, AssistantMessage, Conversation, ExecutionPlan, MessagePart } from './types';

export function isExecutionPlan(value: unknown): value is ExecutionPlan {
  if (!value || typeof value !== 'object') return false;
  const plan = value as ExecutionPlan;
  return typeof plan.planId === 'string' && typeof plan.originRunId === 'string' && typeof plan.goal === 'string'
    && Number.isSafeInteger(plan.version) && plan.version > 0 && planStatuses.includes(plan.status)
    && (plan.status === 'WAITING_USER' ? typeof plan.waitingRunId === 'string' && plan.waitingRunId.length > 0
      : plan.waitingRunId == null)
    && Array.isArray(plan.todos) && plan.todos.length > 0
    && plan.todos.every(item => item && typeof item.id === 'string' && typeof item.title === 'string'
      && todoStatuses.includes(item.status) && (item.note == null || typeof item.note === 'string'));
}

/** 续答会创建新消息，进度仍然归属于首次创建计划的回复。 */
export function applyPlanUpdate(
  conversations: Conversation[], sessionId: string, answerId: string, plan: ExecutionPlan,
): Conversation[] {
  return conversations.map(conversation => {
    if (conversation.id !== sessionId) return conversation;
    const origin = conversation.messages.find(message => message.role === 'assistant' && message.plan?.planId === plan.planId);
    const target = origin?.id ?? answerId;
    return { ...conversation, messages: conversation.messages.map(message => {
      if (message.id !== target || message.role !== 'assistant') return message;
      if (message.plan && message.plan.version >= plan.version) return message;
      return { ...message, plan };
    }) };
  });
}

/** 同轮思考增量追加到同一思考分片。 */
function setRoundReasoning(parts: MessagePart[], iteration: number, text: string): MessagePart[] {
  const index = parts.findIndex(part => part.kind === 'reasoning' && part.iteration === iteration);
  if (index < 0) return text ? [...parts, { kind: 'reasoning', iteration, text }] : parts;
  return parts.map((part, position) => position === index && part.kind === 'reasoning'
    ? { ...part, text: part.text + text } : part);
}

/** 同轮增量追加，模型完成时用聚合正文校正该轮已经显示的内容。 */
function setRoundText(parts: MessagePart[], iteration: number, text: string, append = false): MessagePart[] {
  const index = parts.findIndex(part => part.kind === 'text' && part.iteration === iteration);
  if (index < 0) return text ? [...parts, { kind: 'text', iteration, text }] : parts;
  return parts.map((part, position) => position === index && part.kind === 'text'
    ? { ...part, text: append ? part.text + text : text } : part);
}

export function finishResponse(
  message: AssistantMessage,
  state: Exclude<AssistantMessage['state'], 'streaming'>,
  note: string | null,
): AssistantMessage {
  if (message.state !== 'streaming') return message;
  return {
    ...message, state, note,
    // 停止接收事件后，工具可能已经执行，只有收到回执才能确认结果。
    parts: message.parts.map(part => part.kind === 'tool' && part.state === 'running'
      ? { ...part, state: 'unknown' } : part),
  };
}

export function applyAgentEvent(message: AssistantMessage, event: AgentEvent): AssistantMessage {
  if (message.state !== 'streaming') return message;
  switch (event.type) {
    case 'PLAN_UPDATED':
    case 'STARTED': return message;
    case 'MODEL_STARTED': return { ...message, phase: 'model' };
    case 'REASONING_DELTA':
      return { ...message, phase: 'reasoning', parts: setRoundReasoning(message.parts, event.iteration, event.text ?? '') };
    case 'TEXT_DELTA':
      return { ...message, phase: 'model', parts: setRoundText(message.parts, event.iteration, event.text ?? '', true) };
    case 'MODEL_COMPLETED':
      return { ...message, parts: setRoundText(message.parts, event.iteration, event.text ?? '') };
    case 'TOOL_STARTED':
    case 'TOOL_COMPLETED':
    case 'TOOL_SKIPPED': {
      if (!event.tool) return message;
      const tool = event.tool;
      const state = event.type === 'TOOL_STARTED' ? 'running' : event.type === 'TOOL_SKIPPED' ? 'skipped' : tool.error ? 'error' : 'success';
      const part: MessagePart = { kind: 'tool', iteration: event.iteration, tool, state };
      // 模型可以在下一轮复用调用 ID，回执须匹配发起调用的模型轮次。
      const matches = (item: MessagePart) => item.kind === 'tool'
        && item.iteration === event.iteration && item.tool.id === tool.id;
      const exists = message.parts.some(matches);
      return {
        ...message, phase: 'tool',
        parts: exists ? message.parts.map(item => matches(item) ? part : item)
          : [...message.parts, part],
      };
    }
    case 'ERROR': return finishResponse(message, 'failed', event.text ?? '模型请求失败，请重试。');
    case 'COMPLETED':
      if (event.status === 'ITERATION_LIMIT') return finishResponse(message, 'limit', '已达到最大执行轮次，未生成最终回答。可以简化问题后重试。');
      if (event.status === 'CANCELLED') return finishResponse(message, 'stopped', '已停止，已保留收到的内容。');
      if (event.status === 'FAILED') return finishResponse(message, 'failed', event.text ?? '请求失败，请重试。');
      const finished = finishResponse({
        ...message,
        parts: event.text === null ? message.parts : setRoundText(message.parts, event.iteration, event.text),
      }, 'completed', null);
      return {
        ...finished,
        // 父调用可能在前一轮发起，本轮 ask_user 也在等同一份答复。
        parts: finished.parts.map(part => {
          if (part.kind !== 'tool' || part.state !== 'unknown') return part;
          const parent = part.tool.id === event.pendingToolCallId;
          const question = part.tool.name === 'ask_user' && part.iteration === event.iteration
            && part.tool.id === event.pendingQuestion?.toolCallId;
          return parent || question ? { ...part, state: 'pending' } : part;
        }),
      };
  }
}

export function updateResponse(
  conversations: Conversation[],
  sessionId: string,
  messageId: string,
  update: (message: AssistantMessage) => AssistantMessage,
  questionUpdate?: Pick<Conversation, 'pendingQuestion'>,
): Conversation[] {
  return conversations.map(conversation => conversation.id === sessionId ? {
    ...conversation,
    ...questionUpdate,
    messages: conversation.messages.map(message => message.id === messageId && message.role === 'assistant'
      ? update(message) : message),
  } : conversation);
}
