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
    reindexKnowledgeDocument: vi.fn(),
  };
});

describe('KnowledgeBaseManager', () => {
  beforeEach(() => {
    vi.clearAllMocks();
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

    vi.mocked(api.listKnowledgeBases).mockResolvedValue([kb1]);
    vi.mocked(api.listKnowledgeDocuments).mockResolvedValue([doc1]);
    vi.mocked(api.getKnowledgeDocument).mockResolvedValue(doc1);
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

  it('displays failure reason and triggers reindex for FAILED documents', async () => {
    const kb1 = {
      id: 'kb-1',
      name: '业务口径',
      description: '',
      documentCount: 1,
      updatedAt: '2026-12-12T00:00:00Z',
    };
    const failedDoc = {
      id: 'doc-1',
      knowledgeBaseId: 'kb-1',
      title: '复购率定义',
      content: '# 复购率',
      indexStatus: 'FAILED' as const,
      chunkCount: 0,
      indexError: 'OpenRouter HTTP 429',
      indexedAt: null,
      updatedAt: '2026-12-12T00:01:00Z',
    };
    const recoveredDoc = {
      ...failedDoc,
      indexStatus: 'INDEXED' as const,
      chunkCount: 1,
      indexError: null,
      indexedAt: '2026-12-12T00:03:00Z',
    };

    vi.mocked(api.listKnowledgeBases).mockResolvedValue([kb1]);
    vi.mocked(api.listKnowledgeDocuments).mockResolvedValue([failedDoc]);
    vi.mocked(api.getKnowledgeDocument).mockResolvedValue(failedDoc);
    vi.mocked(api.reindexKnowledgeDocument).mockResolvedValue(recoveredDoc);

    render(<KnowledgeBaseManager onClose={() => {}} />);

    await screen.findByText(/OpenRouter HTTP 429/);
    fireEvent.click(screen.getByRole('button', { name: '重新索引' }));

    await waitFor(() => {
      expect(api.reindexKnowledgeDocument).toHaveBeenCalledWith('kb-1', 'doc-1', expect.anything());
    });
    await screen.findAllByText('已索引');
  });
});
