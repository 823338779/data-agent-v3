import { compressionStatuses, workflowNodeStatuses, type AgentEvent } from './types';

const eventTypes = new Set(['STARTED', 'MODEL_STARTED', 'REASONING_DELTA', 'TEXT_DELTA', 'MODEL_COMPLETED',
  'TOOL_STARTED', 'TOOL_COMPLETED', 'TOOL_SKIPPED', 'WORKFLOW_NODE', 'CONTEXT_COMPRESSION', 'COMPLETED', 'ERROR']);
const statuses = new Set(['COMPLETED', 'ITERATION_LIMIT', 'FAILED', 'CANCELLED', null]);

function parseEvent(data: string, eventName: string, sessionId: string): AgentEvent {
  let value: unknown;
  try {
    value = JSON.parse(data);
  } catch {
    throw new Error('服务端响应格式错误，请重试。');
  }
  if (typeof value !== 'object' || value === null) throw new Error('服务端响应格式错误，请重试。');
  const event = value as AgentEvent;
  const compression = event.compression;
  if (event.type === 'CONTEXT_COMPRESSION' && (!compression || !compressionStatuses.includes(compression.status)
    || (compression.visitId !== null && typeof compression.visitId !== 'string')
    || !Number.isInteger(compression.messageCount) || !Number.isInteger(compression.tokensBefore)
    || (compression.tokensAfter !== null && !Number.isInteger(compression.tokensAfter))
    || (compression.durationMs !== null && !Number.isInteger(compression.durationMs)))) {
    throw new Error('上下文压缩事件格式错误。');
  }
  const node = event.node;
  if (event.type === 'WORKFLOW_NODE' && (!node || typeof node.instanceId !== 'string'
    || typeof node.workflowName !== 'string' || typeof node.nodeId !== 'string' || typeof node.visitId !== 'string'
    || !workflowNodeStatuses.includes(node.status) || (node.output !== null && typeof node.output !== 'string'))) {
    throw new Error('工作流节点事件格式错误。');
  }
  if (!eventTypes.has(event.type) || eventName !== event.type
    || !Number.isInteger(event.iteration) || event.iteration < 0
    || (event.text !== null && typeof event.text !== 'string')
    || !statuses.has(event.status)
    || (event.tool !== null && (typeof event.tool !== 'object'
      || typeof event.tool.id !== 'string' || typeof event.tool.name !== 'string'
      || typeof event.tool.arguments !== 'string' || typeof event.tool.error !== 'boolean'
      || (event.tool.visitId !== undefined && typeof event.tool.visitId !== 'string')
      || (event.tool.result !== null && typeof event.tool.result !== 'string')
      || (event.tool.durationMs !== null && typeof event.tool.durationMs !== 'number')))) {
    throw new Error('服务端响应格式错误，请重试。');
  }
  if (event.sessionId !== sessionId) throw new Error('响应会话不匹配，请重新发送。');
  return event;
}

export async function readAgentStream(
  response: Response,
  sessionId: string,
  onEvent: (event: AgentEvent) => void,
  signal?: AbortSignal,
): Promise<void> {
  if (!response.ok) {
    let message = `请求失败（HTTP ${response.status}），请稍后重试。`;
    try {
      const body: unknown = await response.json();
      if (typeof body === 'object' && body !== null && 'message' in body && typeof body.message === 'string') {
        message = body.message;
      }
    } catch { /* Non-JSON HTTP errors keep the status-based message. */ }
    throw new Error(message);
  }
  if (!response.body || !response.headers.get('content-type')?.includes('text/event-stream')) {
    throw new Error('服务端没有返回流式响应，请检查后端服务。');
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder('utf-8', { fatal: true });
  let buffer = '';
  let eventName = '';
  let data: string[] = [];
  let terminal = false;

  function line(value: string) {
    if (value === '') {
      if (data.length && !terminal) {
        const event = parseEvent(data.join('\n'), eventName, sessionId);
        terminal = event.type === 'COMPLETED' || event.type === 'ERROR';
        onEvent(event);
      }
      eventName = '';
      data = [];
      return;
    }
    if (value.startsWith(':')) return;
    const colon = value.indexOf(':');
    const field = colon < 0 ? value : value.slice(0, colon);
    const content = colon < 0 ? '' : value.slice(colon + 1).replace(/^ /, '');
    if (field === 'event') eventName = content;
    if (field === 'data') data.push(content);
  }

  // 网络分块可能正好切在 CR 和 LF 之间，末尾的 CR 要留到下一个分块再判定。
  function feed(chunk: string, end = false) {
    buffer += chunk;
    let start = 0;
    for (let index = 0; index < buffer.length; index++) {
      const character = buffer[index];
      if (character !== '\r' && character !== '\n') continue;
      if (character === '\r' && index === buffer.length - 1 && !end) break;
      line(buffer.slice(start, index));
      if (character === '\r' && buffer[index + 1] === '\n') index++;
      start = index + 1;
    }
    buffer = buffer.slice(start);
  }

  const cancelRead = () => { void reader.cancel().catch(() => {}); };
  signal?.addEventListener('abort', cancelRead, { once: true });
  try {
    signal?.throwIfAborted();
    while (!terminal) {
      const chunk = await reader.read();
      signal?.throwIfAborted();
      if (chunk.done) {
        feed(decoder.decode(), true);
        break;
      }
      feed(decoder.decode(chunk.value, { stream: true }));
    }
    // 收到业务终态才算结束。传输层提前关闭时，调用方通过历史接口核对 Run 状态。
    if (!terminal) throw new Error('事件连接已断开，请从会话历史确认运行状态。');
  } finally {
    signal?.removeEventListener('abort', cancelRead);
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
