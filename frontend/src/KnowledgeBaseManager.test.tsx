import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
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
    indexStatus: 'INDEXED' as const,
    chunkCount: 2,
    indexError: null,
    indexedAt: '2026-12-12T00:01:00Z',
    updatedAt: '2026-12-12T00:01:00Z',
  };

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
});
