import type { Conversation } from './types';

const CONVERSATIONS = '/api/conversations';

export type RecentConversation = { threadId: string; title: string };

async function get(path: string, signal: AbortSignal) {
  const response = await fetch(path, { signal, headers: { Accept: 'application/json' } });
  if (!response.ok) throw new Error('暂时无法读取对话记录。');
  return await response.json();
}

export async function fetchRecent(signal: AbortSignal): Promise<RecentConversation[]> {
  const list: unknown = await get(CONVERSATIONS, signal);
  if (!Array.isArray(list) || list.some(row => !row || typeof row.threadId !== 'string' || typeof row.title !== 'string')) {
    throw new Error('对话列表格式无效。');
  }
  return list;
}

export async function fetchHistory(id: string, signal: AbortSignal): Promise<Conversation> {
  const entry = await get(CONVERSATIONS + '/' + encodeURIComponent(id), signal);
  if (!entry || entry.id !== id || typeof entry.title !== 'string' || !Array.isArray(entry.messages)) {
    throw new Error('对话记录格式无效。');
  }
  return entry;
}

/** 最近列表只加入口，不覆盖现有草稿、流式输出或已打开的快照。 */
export function mergeRecent(current: Conversation[], recent: RecentConversation[]): Conversation[] {
  const known = new Set(current.map(item => item.id));
  return [...current, ...recent.filter(item => !known.has(item.threadId))
    .map(item => ({ id: item.threadId, title: item.title, messages: [], unloaded: true }))];
}

export function mergeHistory(current: Conversation[], snapshot: Conversation, streamActive: boolean): Conversation[] {
  if (streamActive) return current;
  return current.map(item => item.id === snapshot.id ? snapshot : item);
}
