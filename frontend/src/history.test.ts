import { describe, expect, it, vi } from 'vitest';
import { fetchRecent, mergeHistory, mergeRecent } from './history';
import type { Conversation } from './types';

describe('对话历史恢复', () => {
  const draft: Conversation = { id: 'draft', title: '新对话', messages: [] };

  it('最近列表不把现有会话覆盖为空历史', () => {
    expect(mergeRecent([draft], [{ sessionId: 'draft', title: '过期标题' }, { sessionId: 'old', title: '旧会话' }]))
      .toEqual([draft, { id: 'old', title: '旧会话', messages: [], unloaded: true }]);
  });

  it('迟到的快照不覆盖实时 SSE，非活动会话可以恢复', () => {
    const original = [draft];
    const snapshot: Conversation = { ...draft, title: '已保存', messages: [{ id: 'q', role: 'user', content: '原问题' }] };
    expect(mergeHistory(original, snapshot, true)).toBe(original);
    expect(mergeHistory(original, snapshot, false)).toEqual([snapshot]);
  });

  it('查询失败不是空历史', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 503 })));
    try {
      await expect(fetchRecent(new AbortController().signal)).rejects.toThrow('暂时无法读取');
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
