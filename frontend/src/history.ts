import type { BranchChoice, Conversation } from './types';
import { apiJson } from './api';

const CONVERSATIONS = '/api/conversations';

export type RecentConversation = { sessionId: string; title: string; gitBranch?: BranchChoice };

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
  return entry;
}

export async function renameConversation(sessionId: string, title: string): Promise<string> {
  const saved = await apiJson<{ title: string }>(CONVERSATIONS + '/' + encodeURIComponent(sessionId) + '/title', {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ title }),
  });
  return saved.title;
}

/** 最近列表补充会话入口和已锁定的分支，保留本地标题、草稿和流式回复。 */
export function mergeRecent(current: Conversation[], recent: RecentConversation[]): Conversation[] {
  const summaries = new Map(recent.map(item => [item.sessionId, item]));
  const conversations = current.map(item => {
    const summary = summaries.get(item.id);
    summaries.delete(item.id);
    return !item.gitBranch && summary?.gitBranch ? { ...item, gitBranch: summary.gitBranch } : item;
  });
  for (const { sessionId, title, gitBranch } of summaries.values()) {
    conversations.push({ id: sessionId, title, gitBranch, messages: [], unloaded: true });
  }
  return conversations;
}

/** 历史请求可能晚于实时回复返回，活动请求保留已经接收的内容。 */
export function mergeHistory(current: Conversation[], snapshot: Conversation, streamActive: boolean): Conversation[] {
  if (streamActive) return current;
  return current.map(item => {
    if (item.id !== snapshot.id) return item;
    if (item.odsBinding && !snapshot.odsBinding) return item;
    return { ...snapshot, gitBranch: snapshot.gitBranch ?? item.gitBranch };
  });
}
