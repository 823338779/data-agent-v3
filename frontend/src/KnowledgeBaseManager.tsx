import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {
  createKnowledgeBase,
  createKnowledgeDocument,
  deleteKnowledgeBase,
  deleteKnowledgeDocument,
  getKnowledgeDocument,
  listKnowledgeBases,
  listKnowledgeDocuments,
  reindexKnowledgeDocument,
  updateKnowledgeBase,
  updateKnowledgeDocument,
} from './api';
import type {
  KnowledgeBaseSummary,
  KnowledgeDocumentDetail,
  KnowledgeDocumentSummary,
  KnowledgeIndexStatus,
} from './api';
import { Icon } from './Icons';

const STATUS_LABELS: Record<KnowledgeIndexStatus, string> = {
  INDEXED: '已索引',
  PENDING: '索引中',
  FAILED: '索引失败',
};

const markdownPlugins = [remarkGfm];

export default function KnowledgeBaseManager({ onClose }: { onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const lifetime = useRef<AbortController | null>(null);

  const [bases, setBases] = useState<KnowledgeBaseSummary[]>([]);
  const [selectedKbId, setSelectedKbId] = useState<string | null>(null);
  const [kbFormMode, setKbFormMode] = useState<'none' | 'create' | 'edit'>('none');
  const [kbName, setKbName] = useState('');
  const [kbDescription, setKbDescription] = useState('');

  const [documents, setDocuments] = useState<KnowledgeDocumentSummary[]>([]);
  const [selectedDocId, setSelectedDocId] = useState<string | null>(null);
  const [activeDoc, setActiveDoc] = useState<KnowledgeDocumentDetail | null>(null);
  const [creatingDoc, setCreatingDoc] = useState(false);
  const [docTitle, setDocTitle] = useState('');
  const [docContent, setDocContent] = useState('');
  const [editorMode, setEditorMode] = useState<'edit' | 'preview'>('edit');

  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');

  const selectedKb = bases.find(item => item.id === selectedKbId) ?? null;

  async function loadBases(signal: AbortSignal, preferredKbId?: string | null) {
    setError('');
    try {
      const list = await listKnowledgeBases(signal);
      setBases(list);
      const nextId = preferredKbId && list.some(item => item.id === preferredKbId)
        ? preferredKbId
        : list[0]?.id ?? null;
      setSelectedKbId(nextId);
      if (nextId) {
        await loadDocuments(nextId, signal);
      } else {
        setDocuments([]);
        setSelectedDocId(null);
        setActiveDoc(null);
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '无法加载知识库列表。');
      }
    }
  }

  async function loadDocuments(kbId: string, signal: AbortSignal, preferredDocId?: string | null) {
    setError('');
    try {
      const list = await listKnowledgeDocuments(kbId, signal);
      setDocuments(list);
      const nextDocId = preferredDocId && list.some(item => item.id === preferredDocId)
        ? preferredDocId
        : list[0]?.id ?? null;
      setSelectedDocId(nextDocId);
      setCreatingDoc(false);
      if (nextDocId) {
        const detail = await getKnowledgeDocument(kbId, nextDocId, signal);
        setActiveDoc(detail);
        setDocTitle(detail.title);
        setDocContent(detail.content);
      } else {
        setActiveDoc(null);
        setDocTitle('');
        setDocContent('');
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '无法加载文档列表。');
      }
    }
  }

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    dialog.current?.showModal();
    void loadBases(controller.signal);
    return () => { controller.abort(); };
  }, []);

  async function selectKb(kbId: string) {
    setSelectedKbId(kbId);
    setKbFormMode('none');
    setMessage('');
    await loadDocuments(kbId, lifetime.current!.signal);
  }

  async function selectDoc(docId: string) {
    if (!selectedKbId) return;
    setSelectedDocId(docId);
    setCreatingDoc(false);
    setMessage('');
    setError('');
    try {
      const detail = await getKnowledgeDocument(selectedKbId, docId, lifetime.current!.signal);
      setActiveDoc(detail);
      setDocTitle(detail.title);
      setDocContent(detail.content);
    } catch (failure) {
      if (!lifetime.current?.signal.aborted) {
        setError(failure instanceof Error ? failure.message : '无法读取文档内容。');
      }
    }
  }

  function startCreateKb() {
    setKbFormMode('create');
    setKbName('');
    setKbDescription('');
    setError('');
    setMessage('');
  }

  function startEditKb() {
    if (!selectedKb) return;
    setKbFormMode('edit');
    setKbName(selectedKb.name);
    setKbDescription(selectedKb.description);
    setError('');
    setMessage('');
  }

  async function submitKbForm(event: FormEvent) {
    event.preventDefault();
    const signal = lifetime.current!.signal;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      if (kbFormMode === 'create') {
        const created = await createKnowledgeBase({ name: kbName.trim(), description: kbDescription.trim() }, signal);
        setKbFormMode('none');
        setMessage('知识库已创建。');
        await loadBases(signal, created.id);
      } else if (kbFormMode === 'edit' && selectedKb) {
        const updated = await updateKnowledgeBase(selectedKb.id, { name: kbName.trim(), description: kbDescription.trim() }, signal);
        setKbFormMode('none');
        setBases(current => current.map(item => item.id === updated.id ? updated : item));
        setMessage('知识库信息已更新。');
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '保存知识库失败。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function handleDeleteKb() {
    if (!selectedKb) return;
    const signal = lifetime.current!.signal;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      await deleteKnowledgeBase(selectedKb.id, signal);
      setMessage('知识库已删除。');
      await loadBases(signal);
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '删除知识库失败。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  function startCreateDoc() {
    setCreatingDoc(true);
    setSelectedDocId(null);
    setActiveDoc(null);
    setDocTitle('');
    setDocContent('');
    setEditorMode('edit');
    setError('');
    setMessage('');
  }

  async function saveDocument(event: FormEvent) {
    event.preventDefault();
    if (!selectedKbId) return;
    const signal = lifetime.current!.signal;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      const saved = creatingDoc || !selectedDocId
        ? await createKnowledgeDocument(selectedKbId, { title: docTitle.trim(), content: docContent }, signal)
        : await updateKnowledgeDocument(selectedKbId, selectedDocId, { title: docTitle.trim(), content: docContent }, signal);
      setCreatingDoc(false);
      setSelectedDocId(saved.id);
      setActiveDoc(saved);
      setDocTitle(saved.title);
      setDocContent(saved.content);
      setDocuments(current => {
        const exists = current.some(item => item.id === saved.id);
        return exists ? current.map(item => item.id === saved.id ? saved : item) : [saved, ...current];
      });
      setBases(current => current.map(item => item.id === selectedKbId
        ? { ...item, documentCount: creatingDoc ? item.documentCount + 1 : item.documentCount }
        : item));
      setMessage(saved.indexStatus === 'INDEXED'
        ? `文档已保存并同步至 Elasticsearch（${saved.chunkCount} 个分块）。`
        : '文档原文已保存，但索引同步失败，可点击“重新索引”重试。');
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '保存文档失败。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function handleDeleteDoc() {
    if (!selectedKbId || !selectedDocId) return;
    const signal = lifetime.current!.signal;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      await deleteKnowledgeDocument(selectedKbId, selectedDocId, signal);
      setMessage('文档已删除。');
      await loadBases(signal, selectedKbId);
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '删除文档失败。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function handleReindex() {
    if (!selectedKbId || !selectedDocId) return;
    const signal = lifetime.current!.signal;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      const updated = await reindexKnowledgeDocument(selectedKbId, selectedDocId, signal);
      setActiveDoc(updated);
      setDocuments(current => current.map(item => item.id === updated.id ? updated : item));
      setMessage(updated.indexStatus === 'INDEXED'
        ? `重新索引完成（${updated.chunkCount} 个分块）。`
        : '重新索引仍然失败，请检查模型密钥或 Elasticsearch 状态。');
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '重新索引失败。');
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  return (
    <dialog
      ref={dialog}
      className="kb-dialog"
      aria-labelledby="kb-dialog-title"
      onCancel={event => { event.preventDefault(); onClose(); }}
    >
      <header className="settings-heading">
        <h2 id="kb-dialog-title">知识库管理</h2>
        <button className="icon-button" type="button" aria-label="关闭知识库管理" onClick={onClose}>
          <Icon name="close" />
        </button>
      </header>

      {error ? <p className="account-error" role="alert">{error}</p> : null}
      {message ? <p className="account-message" role="status">{message}</p> : null}

      <div className="kb-layout">
        <section className="kb-column kb-bases" aria-label="知识库列表">
          <div className="kb-column-header">
            <h3>知识库</h3>
            <button className="text-button" type="button" disabled={busy} onClick={startCreateKb}>新建知识库</button>
          </div>

          {kbFormMode !== 'none' ? (
            <form className="kb-inline-form" onSubmit={event => void submitKbForm(event)}>
              <label htmlFor="kb-name">知识库名称</label>
              <input
                id="kb-name"
                required
                value={kbName}
                onChange={event => setKbName(event.target.value)}
                placeholder="例如：财务指标口径"
                disabled={busy}
              />
              <label htmlFor="kb-description">说明（可选）</label>
              <input
                id="kb-description"
                value={kbDescription}
                onChange={event => setKbDescription(event.target.value)}
                placeholder="简要描述适用业务域"
                disabled={busy}
              />
              <div className="kb-inline-actions">
                <button className="primary-button" type="submit" disabled={busy}>保存</button>
                <button className="text-button" type="button" disabled={busy} onClick={() => setKbFormMode('none')}>取消</button>
              </div>
            </form>
          ) : null}

          <ul className="kb-list">
            {bases.map(kb => (
              <li key={kb.id}>
                <button
                  type="button"
                  className={`kb-item ${kb.id === selectedKbId ? 'is-selected' : ''}`}
                  onClick={() => void selectKb(kb.id)}
                >
                  <span className="kb-item-title">{kb.name}</span>
                  <span className="kb-item-meta">{kb.documentCount} 篇文档</span>
                </button>
              </li>
            ))}
          </ul>

          {selectedKb ? (
            <div className="kb-column-footer">
              <button className="text-button" type="button" disabled={busy} onClick={startEditKb}>编辑名称</button>
              <button className="text-button danger-button" type="button" disabled={busy} onClick={() => void handleDeleteKb()}>删除知识库</button>
            </div>
          ) : (
            <p className="field-help">还没有知识库，点击上方“新建知识库”开始创建。</p>
          )}
        </section>

        <section className="kb-column kb-docs" aria-label="文档列表">
          <div className="kb-column-header">
            <h3>Markdown 文档</h3>
            <button className="text-button" type="button" disabled={busy || !selectedKbId} onClick={startCreateDoc}>新建文档</button>
          </div>
          {selectedKb ? (
            documents.length ? (
              <ul className="kb-list">
                {documents.map(doc => (
                  <li key={doc.id}>
                    <button
                      type="button"
                      className={`kb-item ${doc.id === selectedDocId && !creatingDoc ? 'is-selected' : ''}`}
                      onClick={() => void selectDoc(doc.id)}
                    >
                      <span className="kb-item-title">{doc.title}</span>
                      <span className={`kb-status status-${doc.indexStatus.toLowerCase()}`}>
                        {STATUS_LABELS[doc.indexStatus]}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="field-help">当前知识库暂无文档，点击“新建文档”添加 Markdown 知识。</p>
            )
          ) : (
            <p className="field-help">请先选择或创建一个知识库。</p>
          )}
        </section>

        <section className="kb-column kb-editor" aria-label="Markdown 编辑器">
          {selectedKbId && (creatingDoc || activeDoc) ? (
            <form className="kb-doc-form" onSubmit={event => void saveDocument(event)}>
              <div className="kb-editor-toolbar">
                <div className="kb-mode-tabs" role="tablist" aria-label="编辑与预览切换">
                  <button
                    type="button"
                    className={`text-button ${editorMode === 'edit' ? 'is-active' : ''}`}
                    onClick={() => setEditorMode('edit')}
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    className={`text-button ${editorMode === 'preview' ? 'is-active' : ''}`}
                    onClick={() => setEditorMode('preview')}
                  >
                    预览
                  </button>
                </div>
                {activeDoc && !creatingDoc ? (
                  <div className="kb-doc-status-bar">
                    <span className={`kb-status status-${activeDoc.indexStatus.toLowerCase()}`}>
                      {STATUS_LABELS[activeDoc.indexStatus]}
                    </span>
                    {activeDoc.indexStatus === 'INDEXED' ? (
                      <span className="kb-item-meta">{activeDoc.chunkCount} 分块</span>
                    ) : null}
                    {activeDoc.indexStatus === 'FAILED' ? (
                      <button className="text-button" type="button" disabled={busy} onClick={() => void handleReindex()}>
                        重新索引
                      </button>
                    ) : null}
                  </div>
                ) : null}
              </div>

              {activeDoc && !creatingDoc && activeDoc.indexStatus === 'FAILED' && activeDoc.indexError ? (
                <p className="account-error" role="alert">索引失败原因：{activeDoc.indexError}</p>
              ) : null}

              <label htmlFor="kb-doc-title">文档标题</label>
              <input
                id="kb-doc-title"
                required
                value={docTitle}
                onChange={event => setDocTitle(event.target.value)}
                placeholder="例如：净利润指标口径"
                disabled={busy}
              />

              {editorMode === 'edit' ? (
                <>
                  <label htmlFor="kb-doc-content">Markdown 正文</label>
                  <textarea
                    id="kb-doc-content"
                    rows={14}
                    value={docContent}
                    onChange={event => setDocContent(event.target.value)}
                    placeholder="# 标题&#10;&#10;在此编写 Markdown 格式的业务规则与口径说明…"
                    disabled={busy}
                  />
                </>
              ) : (
                <div className="kb-preview markdown">
                  <Markdown skipHtml remarkPlugins={markdownPlugins}>{docContent || '*暂无内容*'}</Markdown>
                </div>
              )}

              <div className="kb-editor-actions">
                <button className="primary-button" type="submit" disabled={busy}>
                  {busy ? '正在保存并索引…' : '保存文档'}
                </button>
                {activeDoc && !creatingDoc ? (
                  <button className="text-button danger-button" type="button" disabled={busy} onClick={() => void handleDeleteDoc()}>
                    删除文档
                  </button>
                ) : null}
              </div>
            </form>
          ) : (
            <p className="field-help">选择左侧文档查看或编辑，或点击“新建文档”创建新的 Markdown 文档。</p>
          )}
        </section>
      </div>
    </dialog>
  );
}
