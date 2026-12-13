import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {
  ApiError,
  bindFeishuDocument,
  createKnowledgeBase,
  createKnowledgeDocument,
  deleteKnowledgeBase,
  deleteKnowledgeDocument,
  getKnowledgeDocument,
  listKnowledgeBases,
  listKnowledgeDocuments,
  syncKnowledgeDocument,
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

const SYNC_MESSAGES = {
  UPDATED: '内容已更新。',
  UNCHANGED: '文档内容未发生变化。',
  REINDEXED: '索引已修复。',
  INDEX_FAILED: '',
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

  const [loadedKbId, setLoadedKbId] = useState<string | null>(null);
  const [documents, setDocuments] = useState<KnowledgeDocumentSummary[]>([]);
  const [selectedDocId, setSelectedDocId] = useState<string | null>(null);
  const [activeDoc, setActiveDoc] = useState<KnowledgeDocumentDetail | null>(null);
  const [creatingDoc, setCreatingDoc] = useState(false);
  const [bindingUrl, setBindingUrl] = useState<string | null>(null);
  const [docTitle, setDocTitle] = useState('');
  const [docContent, setDocContent] = useState('');
  const [editorMode, setEditorMode] = useState<'edit' | 'preview'>('edit');

  const [action, setAction] = useState<'saveKb' | 'deleteKb' | 'saveDoc' | 'deleteDoc' | 'bind' | 'sync' | null>(null);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');

  const selectedKb = bases.find(item => item.id === selectedKbId) ?? null;
  const busy = action !== null;
  const canAddDocument = !busy && selectedKbId !== null && loadedKbId === selectedKbId;
  const savingDoc = action === 'saveDoc';
  const syncing = action === 'sync' || action === 'bind';
  const selectedDocLoaded = activeDoc?.id === selectedDocId && activeDoc.knowledgeBaseId === selectedKbId;

  function renderIndexStatus(doc: KnowledgeDocumentSummary) {
    const status = savingDoc && doc.id === selectedDocId ? 'PENDING' : doc.indexStatus;
    return <span className={`kb-status status-${status.toLowerCase()}`}>{STATUS_LABELS[status]}</span>;
  }

  async function loadBases(signal: AbortSignal, preferredKbId?: string | null) {
    setError('');
    try {
      const list = await listKnowledgeBases(signal);
      if (signal.aborted) return;
      setBases(list);
      const nextId = preferredKbId && list.some(item => item.id === preferredKbId)
        ? preferredKbId
        : list[0]?.id ?? null;
      setSelectedKbId(nextId);
      setBindingUrl(null);
      setCreatingDoc(false);
      setSelectedDocId(null);
      setActiveDoc(null);
      setDocuments([]);
      if (nextId) {
        await loadDocuments(nextId, signal);
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '无法加载知识库列表。');
      }
    }
  }

  async function loadDocuments(kbId: string, signal: AbortSignal, preferredDocId?: string | null) {
    setError('');
    setLoadedKbId(null);
    try {
      const list = await listKnowledgeDocuments(kbId, signal);
      if (signal.aborted) return;
      setDocuments(list);
      setLoadedKbId(kbId);
      const nextDocId = preferredDocId && list.some(item => item.id === preferredDocId)
        ? preferredDocId
        : list[0]?.id ?? null;
      setSelectedDocId(nextDocId);
      setCreatingDoc(false);
      if (nextDocId) {
        const detail = await getKnowledgeDocument(kbId, nextDocId, signal);
        if (signal.aborted) return;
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
    return () => { lifetime.current?.abort(); };
  }, []);

  function changeSelection() {
    lifetime.current?.abort();
    lifetime.current = new AbortController();
    setBindingUrl(null);
    setCreatingDoc(false);
    setSelectedDocId(null);
    setActiveDoc(null);
    setAction(null);
    setMessage('');
    setError('');
    return lifetime.current.signal;
  }

  async function selectKb(kbId: string) {
    const signal = changeSelection();
    setDocuments([]);
    setSelectedKbId(kbId);
    setKbFormMode('none');
    await loadDocuments(kbId, signal);
  }

  async function selectDoc(docId: string) {
    if (!selectedKbId) return;
    const signal = changeSelection();
    setSelectedDocId(docId);
    try {
      const detail = await getKnowledgeDocument(selectedKbId, docId, signal);
      if (signal.aborted) return;
      setActiveDoc(detail);
      setDocTitle(detail.title);
      setDocContent(detail.content);
    } catch (failure) {
      if (!signal.aborted) {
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
    setAction('saveKb');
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
      if (!signal.aborted) setAction(null);
    }
  }

  async function handleDeleteKb() {
    if (!selectedKb) return;
    const signal = lifetime.current!.signal;
    setAction('deleteKb');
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
      if (!signal.aborted) setAction(null);
    }
  }

  function startCreateDoc() {
    changeSelection();
    setCreatingDoc(true);
    setDocTitle('');
    setDocContent('');
    setEditorMode('edit');
  }

  function showSavedDocument(saved: KnowledgeDocumentDetail, created: boolean) {
    setBindingUrl(null);
    setCreatingDoc(false);
    setSelectedDocId(saved.id);
    setActiveDoc(saved);
    setDocTitle(saved.title);
    setDocContent(saved.content);
    setDocuments(current => created ? [saved, ...current] : current.map(item => item.id === saved.id ? saved : item));
    if (created) {
      setBases(current => current.map(item => item.id === saved.knowledgeBaseId
        ? { ...item, documentCount: item.documentCount + 1 }
        : item));
    }
  }

  async function syncFeishu() {
    if (!selectedKbId || busy) return;
    const signal = lifetime.current!.signal;
    setAction(bindingUrl !== null ? 'bind' : 'sync');
    setError('');
    setMessage('');
    try {
      if (bindingUrl !== null) {
        const doc = await bindFeishuDocument(selectedKbId, bindingUrl.trim(), signal);
        if (signal.aborted) return;
        showSavedDocument(doc, true);
        if (doc.indexStatus === 'INDEXED') setMessage('飞书文档已绑定并同步。');
      } else if (activeDoc) {
        const result = await syncKnowledgeDocument(selectedKbId, activeDoc.id, signal);
        if (signal.aborted) return;
        showSavedDocument(result.document, false);
        setMessage(SYNC_MESSAGES[result.outcome]);
      }
    } catch (failure) {
      if (signal.aborted) return;
      if (activeDoc?.source && failure instanceof ApiError && failure.code.startsWith('FEISHU_')) {
        showSavedDocument({ ...activeDoc, source: { ...activeDoc.source, readError: failure.message } }, false);
      } else {
        setError(failure instanceof Error ? failure.message : '飞书文档同步失败。');
      }
    } finally {
      if (!signal.aborted) setAction(null);
    }
  }

  async function saveDocument(event: FormEvent) {
    event.preventDefault();
    if (!selectedKbId) return;
    const signal = lifetime.current!.signal;
    setAction('saveDoc');
    setError('');
    setMessage('');
    try {
      const payload = { title: docTitle.trim(), content: docContent };
      const saved = selectedDocId
        ? await updateKnowledgeDocument(selectedKbId, selectedDocId, payload, signal)
        : await createKnowledgeDocument(selectedKbId, payload, signal);
      showSavedDocument(saved, creatingDoc);
      if (saved.indexStatus === 'INDEXED') {
        setMessage(saved.chunkCount
          ? `文档已保存，已更新 ${saved.chunkCount} 个分块的向量和 Elasticsearch 索引。`
          : '已保存空文档，Elasticsearch 中不再保留该文档的分块。');
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(failure instanceof Error ? failure.message : '保存文档失败。');
      }
    } finally {
      if (!signal.aborted) setAction(null);
    }
  }

  async function handleDeleteDoc() {
    if (!selectedKbId || !selectedDocId) return;
    const signal = lifetime.current!.signal;
    setAction('deleteDoc');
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
      if (!signal.aborted) setAction(null);
    }
  }

  const feishuPanel = bindingUrl !== null || (selectedDocLoaded && activeDoc?.source);
  const feedback = (
    <>
      {error ? <p className="account-error" role="alert">{error}</p> : null}
      {message ? <p className="account-message" role="status">{message}</p> : null}
    </>
  );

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

      {!feishuPanel && feedback}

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
                  disabled={busy && !syncing}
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
            <h3>文档</h3>
            <div className="kb-doc-tools">
              <button className="text-button" type="button" disabled={!canAddDocument} onClick={startCreateDoc}>新建文档</button>
              <button className="text-button" type="button" disabled={!canAddDocument}
                onClick={() => { changeSelection(); setBindingUrl(''); }}>绑定飞书文档</button>
            </div>
          </div>
          {selectedKb ? (
            documents.length ? (
              <ul className="kb-list">
                {documents.map(doc => (
                  <li key={doc.id}>
                    <button
                      type="button"
                      className={`kb-item ${doc.id === selectedDocId && !creatingDoc ? 'is-selected' : ''}`}
                      disabled={busy && !syncing}
                      onClick={() => void selectDoc(doc.id)}
                    >
                      <span className="kb-item-title">{doc.title}</span>
                      {doc.source?.readError ? <span className="kb-status status-failed">读取失败</span> : renderIndexStatus(doc)}
                    </button>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="field-help">当前知识库暂无文档。可新建 Markdown 文档或绑定飞书文档。</p>
            )
          ) : (
            <p className="field-help">请先选择或创建一个知识库。</p>
          )}
        </section>

        <section className="kb-column kb-editor" aria-label={feishuPanel ? '飞书文档' : 'Markdown 编辑器'}>
          {bindingUrl !== null ? (
            <form className="kb-doc-form kb-feishu" onSubmit={event => { event.preventDefault(); void syncFeishu(); }}>
              <h3>绑定飞书文档</h3>
              <label htmlFor="kb-feishu-url">飞书文档链接</label>
              <input id="kb-feishu-url" type="url" required value={bindingUrl} disabled={busy}
                placeholder="https://example.feishu.cn/docx/…"
                onChange={event => setBindingUrl(event.target.value)} />
              <p className="field-help">支持新版文档和指向新版文档的知识空间链接。绑定后立即导入 Markdown 正文，每天北京时间 03:00 自动检查，也可手动同步。</p>
              <div className="kb-source-notes">
                <strong>导入前请确认授权范围</strong>
                <p>系统使用飞书应用身份读取。持有链接的系统用户均可导入应用有权访问的文档，即使其个人账号没有权限。</p>
                <p>撤销应用权限后，已导入的副本仍可检索。删除内部文档会停止同步，飞书原文保留。</p>
                <p>文档分块会发送到配置的向量服务（默认 OpenRouter），召回片段会提供给当前对话模型。</p>
              </div>
              {feedback}
              <div className="kb-editor-actions">
                <button className="primary-button" type="submit" disabled={busy || !bindingUrl.trim()}>
                  {syncing ? '同步中…' : '绑定并同步'}
                </button>
                <button className="text-button" type="button" disabled={busy} onClick={changeSelection}>取消</button>
              </div>
            </form>
          ) : selectedDocLoaded && activeDoc?.source ? (
            <div className="kb-doc-form kb-feishu">
              <div className="kb-editor-toolbar">
                <span className="kb-source-label">飞书文档 · 只读</span>
                <a href={activeDoc.source.url} target="_blank" rel="noopener noreferrer">打开飞书原文 ↗</a>
              </div>
              <h3>{activeDoc.title}</h3>
              <div className="kb-doc-status-bar">
                {renderIndexStatus(activeDoc)}
                {activeDoc.indexStatus === 'INDEXED' && <span>{activeDoc.chunkCount} 分块</span>}
                <span>最近成功索引 {activeDoc.indexedAt ? new Date(activeDoc.indexedAt).toLocaleString('zh-CN') : '尚未索引'}</span>
              </div>
              {activeDoc.source.readError ? (
                <p className="account-error" role="alert">原文读取失败，已保留旧内容。{activeDoc.source.readError}</p>
              ) : null}
              {activeDoc.indexStatus === 'FAILED' ? (
                <p className="account-error" role="alert">正文已保存，索引更新失败。{activeDoc.indexError} 可点击“立即同步”重试。</p>
              ) : null}
              <div className="kb-preview markdown" aria-label="飞书文档正文">
                <Markdown skipHtml remarkPlugins={markdownPlugins} components={{ img: ({ alt }) => alt }}>
                  {activeDoc.content || '原文暂无正文。'}
                </Markdown>
              </div>
              {feedback}
              <div className="kb-editor-actions">
                <button className="primary-button" type="button" disabled={busy} onClick={() => void syncFeishu()}>
                  {syncing ? '同步中…' : '立即同步'}
                </button>
                <button className="text-button danger-button" type="button" disabled={busy} onClick={() => void handleDeleteDoc()}>
                  删除文档
                </button>
              </div>
            </div>
          ) : selectedKbId && (creatingDoc || selectedDocLoaded) ? (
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
                {activeDoc ? (
                  <div className="kb-doc-status-bar" aria-live="polite">
                    {renderIndexStatus(activeDoc)}
                    {activeDoc.indexStatus === 'INDEXED' && !savingDoc ? (
                      <span className="kb-item-meta">{activeDoc.chunkCount} 分块</span>
                    ) : null}
                  </div>
                ) : null}
              </div>

              {activeDoc?.indexStatus === 'FAILED' && !savingDoc ? (
                <p className="account-error" role="alert">
                  文档已保存，索引更新失败{activeDoc.indexError ? `（${activeDoc.indexError}）` : ''}。再次保存即可重试。
                </p>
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
                  {savingDoc ? '正在保存并索引…' : creatingDoc ? '保存文档' : '保存并重新计算向量'}
                </button>
                {activeDoc && !creatingDoc ? (
                  <button className="text-button danger-button" type="button" disabled={busy} onClick={() => void handleDeleteDoc()}>
                    删除文档
                  </button>
                ) : null}
              </div>
            </form>
          ) : (
            <p className="field-help">选择文档查看内容，或新建文档、绑定飞书文档。</p>
          )}
        </section>
      </div>
    </dialog>
  );
}
