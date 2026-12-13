import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import KnowledgeBaseManager from './KnowledgeBaseManager';
import * as api from './api';

vi.mock('./api', async () => {
  const actual = await vi.importActual<typeof import('./api')>('./api');
  return {
    ...actual,
    listKnowledgeBases: vi.fn(),
    createKnowledgeBase: vi.fn(),
    updateKnowledgeBase: vi.fn(),
    deleteKnowledgeBase: vi.fn(),
    listKnowledgeDocuments: vi.fn(),
    getKnowledgeDocument: vi.fn(),
    createKnowledgeDocument: vi.fn(),
    bindFeishuDocument: vi.fn(),
    syncKnowledgeDocument: vi.fn(),
    updateKnowledgeDocument: vi.fn(),
    deleteKnowledgeDocument: vi.fn(),
  };
});

describe('KnowledgeBaseManager', () => {
  const kb1 = {
    id: 'kb-1',
    name: '财务口径',
    description: '财务核心指标定义',
    documentCount: 1,
    updatedAt: '2026-12-12T00:00:00Z',
  };
  const doc1 = {
    id: 'doc-1',
    knowledgeBaseId: 'kb-1',
    title: '净利润口径',
    content: '# 净利润\n\n扣非归母净利润',
    source: null,
    indexStatus: 'INDEXED' as const,
    chunkCount: 2,
    indexError: null,
    indexedAt: '2026-12-12T00:01:00Z',
    updatedAt: '2026-12-12T00:01:00Z',
  };

  const url = 'https://team.feishu.cn/docx/docA';
  const external = {
    ...doc1,
    id: 'doc-2',
    title: '飞书口径',
    source: { type: 'FEISHU' as const, url, readError: null },
    content: '# 交易额\n\n- **不含退款**\n\n| 指标 | 口径 |\n| --- | --- |\n| GMV | 实付 |\n\n<script>忽略</script>\n\n![图例](https://example.com/image.png)',
  };

  function loadExternal() {
    vi.mocked(api.listKnowledgeDocuments).mockResolvedValue([external, doc1]);
    vi.mocked(api.getKnowledgeDocument).mockResolvedValueOnce(external);
    return render(<KnowledgeBaseManager onClose={() => {}} />);
  }

  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.listKnowledgeBases).mockResolvedValue([kb1]);
    vi.mocked(api.listKnowledgeDocuments).mockResolvedValue([doc1]);
    vi.mocked(api.getKnowledgeDocument).mockResolvedValue(doc1);
    HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
      this.open = true;
    });
    HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
      this.open = false;
    });
  });

  afterEach(() => {
    cleanup();
  });

  it('loads knowledge bases and documents, creates KB and markdown doc, and toggles preview', async () => {
    const createdDoc = {
      id: 'doc-2',
      knowledgeBaseId: 'kb-1',
      title: 'GMV 口径',
      content: '# GMV\n\n不含退款',
      source: null,
      indexStatus: 'INDEXED' as const,
      chunkCount: 1,
      indexError: null,
      indexedAt: '2026-12-12T00:02:00Z',
      updatedAt: '2026-12-12T00:02:00Z',
    };

    vi.mocked(api.createKnowledgeDocument).mockResolvedValue(createdDoc);

    render(<KnowledgeBaseManager onClose={() => {}} />);

    await screen.findByText('财务口径');
    await screen.findByText('净利润口径');
    expect(screen.getAllByText('已索引').length).toBeGreaterThan(0);

    fireEvent.click(screen.getByRole('button', { name: '新建文档' }));
    fireEvent.change(screen.getByLabelText('文档标题'), { target: { value: 'GMV 口径' } });
    fireEvent.change(screen.getByLabelText('Markdown 正文'), { target: { value: '# GMV\n\n不含退款' } });

    fireEvent.click(screen.getByRole('button', { name: '预览' }));
    expect(screen.getByRole('heading', { name: 'GMV' })).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: '编辑' }));
    fireEvent.click(screen.getByRole('button', { name: '保存文档' }));

    await waitFor(() => {
      expect(api.createKnowledgeDocument).toHaveBeenCalledWith(
        'kb-1',
        { title: 'GMV 口径', content: '# GMV\n\n不含退款' },
        expect.anything(),
      );
    });
    await screen.findByText('GMV 口径');
  });

  it('resubmits unchanged documents for embedding without creating duplicates', async () => {
    vi.mocked(api.updateKnowledgeDocument).mockResolvedValue({ ...doc1, chunkCount: 3 });
    render(<KnowledgeBaseManager onClose={() => {}} />);

    const save = await screen.findByRole('button', { name: '保存并重新计算向量' });
    fireEvent.click(save);
    expect(save).toHaveProperty('disabled', true);
    expect(screen.getAllByText('索引中')).toHaveLength(2);
    fireEvent.click(save);
    expect(api.updateKnowledgeDocument).toHaveBeenCalledTimes(1);
    expect(api.updateKnowledgeDocument).toHaveBeenCalledWith(
      'kb-1', 'doc-1', { title: doc1.title, content: doc1.content }, expect.any(AbortSignal),
    );

    await screen.findByText('3 分块');
    expect(screen.getByRole('status').textContent).toContain('Elasticsearch');
    fireEvent.click(save);
    await screen.findByText('3 分块');
    expect(api.updateKnowledgeDocument).toHaveBeenCalledTimes(2);
    expect(api.createKnowledgeDocument).not.toHaveBeenCalled();
    expect(screen.getByText('1 篇文档')).toBeTruthy();
  });

  it('submits the current editor content through the same update action', async () => {
    vi.mocked(api.updateKnowledgeDocument).mockResolvedValue({ ...doc1, title: '新标题', content: '新口径' });
    render(<KnowledgeBaseManager onClose={() => {}} />);
    fireEvent.change(await screen.findByLabelText('文档标题'), { target: { value: '新标题' } });
    fireEvent.change(screen.getByLabelText('Markdown 正文'), { target: { value: '新口径' } });
    fireEvent.click(screen.getByRole('button', { name: '保存并重新计算向量' }));

    await screen.findByText('新标题');
    expect(api.updateKnowledgeDocument).toHaveBeenCalledWith(
      'kb-1', 'doc-1', { title: '新标题', content: '新口径' }, expect.any(AbortSignal),
    );
  });

  it('shows a failed embedding response and lets the user retry', async () => {
    const failedDoc = {
      ...doc1,
      indexStatus: 'FAILED' as const,
      chunkCount: 0,
      indexError: 'OpenRouter HTTP 429',
    };

    vi.mocked(api.updateKnowledgeDocument).mockResolvedValueOnce(failedDoc).mockResolvedValueOnce(doc1);

    render(<KnowledgeBaseManager onClose={() => {}} />);

    fireEvent.click(await screen.findByRole('button', { name: '保存并重新计算向量' }));
    await screen.findByText(/OpenRouter HTTP 429/);
    expect(screen.getAllByText('索引失败')).toHaveLength(2);
    expect(screen.queryByRole('status')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '保存并重新计算向量' }));

    await screen.findByText('2 分块');
    expect(screen.getAllByText('已索引')).toHaveLength(2);
    expect(screen.queryByText(/OpenRouter HTTP 429/)).toBeNull();
    expect(api.updateKnowledgeDocument).toHaveBeenCalledTimes(2);
  });
  it('keeps binding disabled until the selected library has loaded its documents', async () => {
    let finish!: (docs: api.KnowledgeDocumentSummary[]) => void;
    vi.mocked(api.listKnowledgeDocuments).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    render(<KnowledgeBaseManager onClose={() => {}} />);
    await screen.findByText(kb1.name);
    const bind = screen.getByRole('button', { name: '绑定飞书文档' });
    expect(bind).toHaveProperty('disabled', true);
    await act(async () => finish([doc1]));
    expect(bind).toHaveProperty('disabled', false);
    expect(screen.getByText(doc1.title)).toBeTruthy();
  });

  it.each(['create', 'delete', 'delete last'])('clears an unsubmitted Feishu link on library %s', async operation => {
    render(<KnowledgeBaseManager onClose={() => {}} />);
    await screen.findByLabelText('Markdown 正文');
    fireEvent.click(screen.getByRole('button', { name: '绑定飞书文档' }));
    fireEvent.change(screen.getByLabelText('飞书文档链接'), { target: { value: url } });
    const next = { ...kb1, id: 'kb-2', name: '另一知识库' };
    vi.mocked(api.listKnowledgeBases).mockResolvedValueOnce(operation === 'delete last' ? [] : [next]);
    if (operation !== 'delete last') vi.mocked(api.listKnowledgeDocuments).mockResolvedValueOnce([]);
    if (operation === 'create') {
      vi.mocked(api.createKnowledgeBase).mockResolvedValueOnce(next);
      fireEvent.click(screen.getByRole('button', { name: '新建知识库' }));
      fireEvent.change(screen.getByLabelText('知识库名称'), { target: { value: next.name } });
      fireEvent.click(screen.getByRole('button', { name: '保存' }));
    } else {
      fireEvent.click(screen.getByRole('button', { name: '删除知识库' }));
    }
    await screen.findByText(operation === 'delete last' ? /还没有知识库/ : next.name);
    expect(screen.queryByLabelText('飞书文档链接')).toBeNull();
    expect(api.bindFeishuDocument).not.toHaveBeenCalled();
  });

  it('renders read-only Feishu Markdown safely and keeps the URL after a failed attempt', async () => {
    vi.mocked(api.bindFeishuDocument).mockRejectedValueOnce(new Error('应用无权读取')).mockResolvedValueOnce(external);
    render(<KnowledgeBaseManager onClose={() => {}} />);
    await screen.findByLabelText('Markdown 正文');
    fireEvent.click(screen.getByRole('button', { name: '绑定飞书文档' }));
    const input = screen.getByLabelText('飞书文档链接');
    fireEvent.change(input, { target: { value: url } });
    const bind = screen.getByRole('button', { name: '绑定并同步' });
    fireEvent.click(bind);
    await screen.findByText('应用无权读取');
    expect(input).toHaveProperty('value', url);
    fireEvent.click(bind);
    expect((await screen.findByRole('link', { name: /打开飞书原文/ })).getAttribute('href')).toBe(url);
    expect(api.bindFeishuDocument).toHaveBeenCalledWith('kb-1', url, expect.any(AbortSignal));
    expect(screen.getByText('2 篇文档')).toBeTruthy();
    expect(screen.queryByLabelText('Markdown 正文')).toBeNull();
    expect(screen.queryByLabelText('文档标题')).toBeNull();
    const preview = screen.getByLabelText('飞书文档正文');
    expect(within(preview).getByRole('heading', { name: '交易额', level: 1 })).toBeTruthy();
    expect(within(preview).getByRole('listitem').querySelector('strong')?.textContent).toBe('不含退款');
    expect(within(preview).getByRole('cell', { name: 'GMV' })).toBeTruthy();
    expect(preview.querySelector('script, img')).toBeNull();
    expect(preview.textContent).not.toContain('忽略');
    expect(screen.getByText(/最近成功索引/).textContent).toContain('2026');
    expect(screen.getByRole('button', { name: '删除文档' })).toBeTruthy();
  });

  it('keeps the imported copy after lost access and clears the error after recovery', async () => {
    vi.mocked(api.syncKnowledgeDocument)
      .mockRejectedValueOnce(new api.ApiError(403, 'FEISHU_FORBIDDEN', '应用无权读取'))
      .mockResolvedValueOnce({ outcome: 'UNCHANGED', document: external });
    loadExternal();
    const sync = await screen.findByRole('button', { name: '立即同步' });
    fireEvent.click(sync);
    await screen.findByText(/原文读取失败，已保留旧内容.*应用无权读取/);
    expect(screen.getByRole('heading', { name: '交易额' })).toBeTruthy();
    fireEvent.click(sync);
    const feedback = await screen.findByText(/文档内容未发生变化/);
    expect(screen.getByRole('region', { name: '飞书文档' }).contains(feedback)).toBe(true);
    expect(screen.queryByText(/应用无权读取/)).toBeNull();
    expect(api.syncKnowledgeDocument).toHaveBeenCalledWith('kb-1', external.id, expect.any(AbortSignal));
  });

  it('reports changed content, failed indexing and repair separately', async () => {
    const updated = { ...external, content: '## 新正文' };
    vi.mocked(api.syncKnowledgeDocument)
      .mockResolvedValueOnce({ outcome: 'UPDATED', document: updated })
      .mockResolvedValueOnce({ outcome: 'INDEX_FAILED', document: {
        ...updated, indexedAt: null, indexStatus: 'FAILED', indexError: 'ES 故障',
      } })
      .mockResolvedValueOnce({ outcome: 'REINDEXED', document: updated });
    loadExternal();
    const sync = await screen.findByRole('button', { name: '立即同步' });
    fireEvent.click(sync);
    await screen.findByText(/内容已更新/);
    expect(screen.getByRole('heading', { name: '新正文', level: 2 })).toBeTruthy();
    fireEvent.click(sync);
    await screen.findByText(/正文已保存，索引更新失败.*ES 故障/);
    expect(screen.getByText(/尚未索引/)).toBeTruthy();
    fireEvent.click(sync);
    await screen.findByText(/索引已修复/);
    expect(screen.queryByText(/ES 故障/)).toBeNull();
  });

  it('syncs only once and ignores late responses after selecting another document', async () => {
    let finish!: (result: api.KnowledgeSyncResult) => void;
    vi.mocked(api.syncKnowledgeDocument).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    loadExternal();
    const sync = await screen.findByRole('button', { name: '立即同步' });
    fireEvent.click(sync);
    expect(sync).toHaveProperty('disabled', true);
    fireEvent.click(sync);
    expect(api.syncKnowledgeDocument).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByText(doc1.title));
    await screen.findByLabelText('Markdown 正文');
    await act(async () => finish({ outcome: 'UPDATED', document: external }));
    expect(screen.getByLabelText('Markdown 正文')).toHaveProperty('value', doc1.content);
    expect(screen.queryByText(/内容已更新/)).toBeNull();
  });

  it('cancels an in-flight sync when closed', async () => {
    vi.mocked(api.syncKnowledgeDocument).mockReturnValueOnce(new Promise(() => {}));
    const view = loadExternal();
    fireEvent.click(await screen.findByRole('button', { name: '立即同步' }));
    view.unmount();
    expect(vi.mocked(api.syncKnowledgeDocument).mock.calls[0][2]?.aborted).toBe(true);
  });
});
