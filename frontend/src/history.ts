import { isExecutionPlan } from './conversation';
import type { AssistantMessage, Conversation } from './types';
import { apiJson } from './api';

const CONVERSATIONS = '/api/conversations';

export type RecentConversation = { sessionId: string; title: string };

async function get(path: string, signal: AbortSignal) {
  return await apiJson<any>(path, { signal, headers: { Accept: 'application/json' } });
}

export async function fetchRecent(signal: AbortSignal): Promise<RecentConversation[]> {
  const list: unknown = await get(CONVERSATIONS, signal);
  if (!Array.isArray(list) || list.some(row => !row || typeof row.sessionId !== 'string' || typeof row.title !== 'string')) {
    throw new Error('对话列表格式无效。');
  }
  return list;
}

export async function fetchHistory(sessionId: string, signal: AbortSignal): Promise<Conversation> {
  const entry = await get(CONVERSATIONS + '/' + encodeURIComponent(sessionId), signal);
  if (!entry || entry.id !== sessionId || typeof entry.title !== 'string' || !Array.isArray(entry.messages)) {
    throw new Error('对话记录格式无效。');
  }
  if (entry.messages.some((message: AssistantMessage) => message.plan != null && !isExecutionPlan(message.plan))) {
    throw new Error('计划进度格式无效。');
  }
  return entry;
}

export async function renameConversation(sessionId: string, title: string): Promise<string> {
  const saved = await apiJson<{ title: string }>(CONVERSATIONS + '/' + encodeURIComponent(sessionId) + '/title', {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ title }),
  });
  return saved.title;
}

/** 最近列表只加入口，不覆盖现有草稿、流式输出或已打开的快照。 */
export function mergeRecent(current: Conversation[], recent: RecentConversation[]): Conversation[] {
  const known = new Set(current.map(item => item.id));
  return [...current, ...recent.filter(item => !known.has(item.sessionId))
    .map(item => ({ id: item.sessionId, title: item.title, messages: [], unloaded: true }))];
}

/** 历史请求可能晚于实时回复返回，活动请求保留已经接收的内容。 */
export function mergeHistory(current: Conversation[], snapshot: Conversation, streamActive: boolean): Conversation[] {
  if (streamActive) return current;
  const versions = new Map(snapshot.messages.flatMap(message =>
    message.role === 'assistant' && message.plan ? [[message.plan.planId, message.plan.version] as const] : []));
  return current.map(item => {
    if (item.id !== snapshot.id) return item;
    const outdated = item.messages.some(message => message.role === 'assistant' && message.plan
      && message.plan.version > (versions.get(message.plan.planId) ?? 0));
    if (outdated || item.odsBinding && !snapshot.odsBinding) return item;
    return snapshot;
  });
}
