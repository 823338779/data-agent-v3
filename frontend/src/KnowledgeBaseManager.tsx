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
import { ArrowUpRight, BookOpen, Eye, Files, FileText, Link2, Pencil, Plus, RefreshCw } from 'lucide-react';
import { AlertBanner } from './components/ui/AlertBanner';
import { Badge } from './components/ui/Badge';
import { Button } from './components/ui/Button';
import { Dialog, DialogClose, DialogTitle } from './components/ui/Dialog';
import { Input } from './components/ui/Input';
import { Textarea } from './components/ui/Textarea';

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
  const lifetime = useRef<AbortController | null>(null);
  const editor = useRef<HTMLElement>(null);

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
    const tone = status === 'INDEXED' ? 'success' : status === 'PENDING' ? 'warning' : 'danger';
    return <Badge tone={tone}>{STATUS_LABELS[status]}</Badge>;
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

  function revealEditor() {
    if (window.innerWidth < 1024) requestAnimationFrame(() => editor.current?.scrollIntoView({ block: 'start' }));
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
      revealEditor();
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
    revealEditor();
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
  const feedback = <>
    {error && <AlertBanner tone="error">{error}</AlertBanner>}
    {message && <AlertBanner tone="success">{message}</AlertBanner>}
  </>;

  return (
    <Dialog onClose={onClose} className="h-[min(780px,88dvh)] max-w-[1160px]">
      <header className="flex h-14 shrink-0 items-center justify-between gap-4 border-b border-zinc-200 px-5">
        <div className="flex items-center gap-4">
          <DialogTitle className="text-lg font-semibold tracking-tight">知识库管理</DialogTitle>
          <p className="hidden text-[13px] text-zinc-500 sm:block">管理 Markdown 文档、飞书同步和索引状态</p>
        </div>
        <DialogClose label="关闭知识库管理" />
      </header>
      {!feishuPanel && (message || error) && <div className="border-b border-zinc-100 px-5 py-2.5">{feedback}</div>}

      <div className="grid min-h-0 flex-1 grid-cols-1 divide-y divide-zinc-200 overflow-y-auto lg:grid-cols-[240px_260px_minmax(0,1fr)] lg:divide-x lg:divide-y-0 lg:overflow-hidden">
        <section className="flex flex-col bg-zinc-50/50 lg:min-h-0" aria-label="知识库列表">
          <div className="kb-column-header">
            <h3 className="font-semibold">知识库</h3>
            <Button size="sm" variant="secondary" disabled={busy} onClick={startCreateKb}>
              <Plus className="size-3.5" />新建知识库
            </Button>
          </div>
          <div className="min-h-0 flex-1 overflow-y-auto px-3 pb-3">
            {kbFormMode !== 'none' && (
              <form className="mb-3 rounded-xl border border-zinc-200 bg-white p-3" onSubmit={event => void submitKbForm(event)}>
                <label htmlFor="kb-name">知识库名称</label>
                <Input id="kb-name" required autoFocus value={kbName} disabled={busy}
                  onChange={event => setKbName(event.target.value)} placeholder="例如：财务指标口径" />
                <label className="mt-3" htmlFor="kb-description">说明（可选）</label>
                <Input id="kb-description" value={kbDescription} disabled={busy}
                  onChange={event => setKbDescription(event.target.value)} placeholder="简要描述适用业务域" />
                <div className="action-bar">
                  <Button variant="ghost" size="sm" disabled={busy} onClick={() => setKbFormMode('none')}>取消</Button>
                  <Button size="sm" type="submit" disabled={busy}>保存</Button>
                </div>
              </form>
            )}
            <ul className="space-y-1 p-0.5 max-lg:max-h-36 max-lg:overflow-y-auto">
              {bases.map(kb => (
                <li key={kb.id}>
                  <button type="button" className="nav-item" aria-pressed={kb.id === selectedKbId}
                    disabled={busy && !syncing} onClick={() => void selectKb(kb.id)} title={kb.name}>
                    <BookOpen className="text-zinc-500" />
                    <span className="flex-1 truncate">{kb.name}</span>
                    <Badge className="tabular-nums">{kb.documentCount} 篇文档</Badge>
                  </button>
                </li>
              ))}
            </ul>
            {!selectedKb && <p className="kb-empty"><BookOpen />还没有知识库，点击上方“新建知识库”开始创建。</p>}
          </div>
          {selectedKb && (
            <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-zinc-200 p-3">
              <Button variant="ghost" size="sm" disabled={busy} onClick={startEditKb}><Pencil className="size-3.5" />编辑名称</Button>
              <Button variant="danger" size="sm" disabled={busy} onClick={() => void handleDeleteKb()}>删除知识库</Button>
            </div>
          )}
        </section>

        <section className="flex flex-col lg:min-h-0" aria-label="文档列表">
          <div className="kb-column-header">
            <h3 className="font-semibold">文档</h3>
            <div className="flex gap-1.5">
              <Button variant="secondary" size="sm" className="px-2" disabled={!canAddDocument} onClick={startCreateDoc}>
                <Plus className="size-3.5" />新建文档
              </Button>
              <Button variant="secondary" size="sm" className="px-2" disabled={!canAddDocument}
                aria-label="绑定飞书文档" onClick={() => { changeSelection(); setBindingUrl(''); revealEditor(); }}>
                <Link2 className="size-3.5" />绑定飞书
              </Button>
            </div>
          </div>
          {selectedKb ? (
            documents.length ? (
              <ul className="min-h-0 space-y-1 overflow-y-auto px-3 pt-0.5 pb-3 max-lg:max-h-44">
                {documents.map(doc => (
                  <li key={doc.id}>
                    <button type="button" className="nav-item aria-pressed:border-transparent aria-pressed:bg-zinc-100 aria-pressed:shadow-none"
                      aria-pressed={doc.id === selectedDocId && !creatingDoc} title={doc.title}
                      disabled={busy && !syncing} onClick={() => void selectDoc(doc.id)}>
                      {doc.source ? <Link2 className="text-zinc-500" /> : <FileText className="text-zinc-500" />}
                      <span className="flex-1 truncate">{doc.title}</span>
                      {doc.source?.readError ? <Badge tone="danger">读取失败</Badge> : renderIndexStatus(doc)}
                    </button>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="kb-empty"><Files />当前知识库暂无文档。可新建 Markdown 文档或绑定飞书文档。</p>
            )
          ) : (
            <p className="kb-empty"><Files />请先选择或创建一个知识库。</p>
          )}
        </section>

        <section ref={editor} className="flex min-w-0 flex-col p-4 sm:p-5 lg:min-h-0 lg:overflow-y-auto"
          aria-label={feishuPanel ? '飞书文档' : 'Markdown 编辑器'}>
          {bindingUrl !== null ? (
            <form onSubmit={event => { event.preventDefault(); void syncFeishu(); }}>
              <h3 className="mb-5 text-base font-semibold">绑定飞书文档</h3>
              <label htmlFor="kb-feishu-url">飞书文档链接</label>
              <Input id="kb-feishu-url" type="url" required autoFocus value={bindingUrl} disabled={busy}
                placeholder="https://example.feishu.cn/docx/…"
                onChange={event => setBindingUrl(event.target.value)} />
              <p className="field-help">支持新版文档和指向新版文档的知识空间链接。绑定后立即导入 Markdown 正文，每天北京时间 03:00 自动检查，也可手动同步。</p>
              <div className="my-5 space-y-2 rounded-xl border border-zinc-200 bg-zinc-50 p-4 text-[13px] leading-relaxed text-zinc-600">
                <strong className="font-semibold text-zinc-900">导入前请确认授权范围</strong>
                <p>系统使用飞书应用身份读取。持有链接的系统用户均可导入应用有权访问的文档，即使其个人账号没有权限。</p>
                <p>撤销应用权限后，已导入的副本仍可检索。删除内部文档会停止同步，飞书原文保留。</p>
                <p>文档分块会发送到配置的向量服务（默认 OpenRouter），召回片段会提供给当前对话模型。</p>
              </div>
              {feedback}
              <div className="action-bar">
                <Button variant="ghost" disabled={busy} onClick={changeSelection}>取消</Button>
                <Button type="submit" disabled={busy || !bindingUrl.trim()}>
                  {syncing ? '同步中…' : '绑定并同步'}
                </Button>
              </div>
            </form>
          ) : selectedDocLoaded && activeDoc?.source ? (
            <div className="flex flex-1 flex-col">
              <div className="space-y-3 rounded-xl border border-zinc-200 p-4">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <Badge><Link2 className="size-3.5" />飞书文档 · 只读</Badge>
                  <a className="inline-flex items-center gap-1 rounded text-[13px] font-medium text-zinc-600 underline-offset-4 hover:text-zinc-900 hover:underline"
                    href={activeDoc.source.url} target="_blank" rel="noopener noreferrer">打开飞书原文<ArrowUpRight /></a>
                </div>
                <h3 className="text-base font-semibold wrap-anywhere">{activeDoc.title}</h3>
                <div className="flex flex-wrap items-center gap-2 text-xs text-zinc-500 tabular-nums">
                  {renderIndexStatus(activeDoc)}
                  {activeDoc.indexStatus === 'INDEXED' && <span>{activeDoc.chunkCount} 分块</span>}
                  <span>最近成功索引 {activeDoc.indexedAt ? new Date(activeDoc.indexedAt).toLocaleString('zh-CN') : '尚未索引'}</span>
                </div>
                <p className="rounded-lg bg-zinc-50 px-3 py-2 text-xs leading-relaxed text-zinc-600">请在飞书中修改原文。系统每天北京时间 03:00 检查更新，也可手动同步。</p>
              </div>
              {activeDoc.source.readError && (
                <AlertBanner className="mt-3" tone="error">原文读取失败，已保留旧内容。{activeDoc.source.readError}</AlertBanner>
              )}
              {activeDoc.indexStatus === 'FAILED' && (
                <AlertBanner className="mt-3" tone="error">正文已保存，索引更新失败。{activeDoc.indexError} 可点击“立即同步”重试。</AlertBanner>
              )}
              <div className="kb-preview markdown my-4" aria-label="飞书文档正文">
                <Markdown skipHtml remarkPlugins={markdownPlugins} components={{ img: ({ alt }) => alt }}>
                  {activeDoc.content || '原文暂无正文。'}
                </Markdown>
              </div>
              {feedback}
              <div className="action-bar">
                <Button variant="danger" disabled={busy} onClick={() => void handleDeleteDoc()}>删除文档</Button>
                <Button disabled={busy} onClick={() => void syncFeishu()}>
                  <RefreshCw className={syncing ? 'animate-spin' : ''} />{syncing ? '同步中…' : '立即同步'}
                </Button>
              </div>
            </div>
          ) : selectedKbId && (creatingDoc || selectedDocLoaded) ? (
            <form key={creatingDoc ? 'new' : selectedDocId} className="flex flex-1 flex-col" onSubmit={event => void saveDocument(event)}>
              <label htmlFor="kb-doc-title">文档标题</label>
              <Input id="kb-doc-title" required autoFocus={creatingDoc} value={docTitle}
                onChange={event => setDocTitle(event.target.value)} placeholder="例如：净利润指标口径" disabled={busy} />
              <div className="my-4 flex flex-wrap items-center justify-between gap-2">
                <div className="flex rounded-lg bg-zinc-100 p-0.5" role="group" aria-label="编辑与预览切换">
                  <Button variant="ghost" size="sm" className="rounded-md aria-pressed:bg-white aria-pressed:text-zinc-900 aria-pressed:shadow-xs" aria-pressed={editorMode === 'edit'}
                    onClick={() => setEditorMode('edit')}><Pencil className="size-3.5" />编辑</Button>
                  <Button variant="ghost" size="sm" className="rounded-md aria-pressed:bg-white aria-pressed:text-zinc-900 aria-pressed:shadow-xs" aria-pressed={editorMode === 'preview'}
                    onClick={() => setEditorMode('preview')}><Eye className="size-3.5" />预览</Button>
                </div>
                {activeDoc && (
                  <div className="flex items-center gap-2 text-xs text-zinc-500 tabular-nums" aria-live="polite">
                    {renderIndexStatus(activeDoc)}
                    {activeDoc.indexStatus === 'INDEXED' && !savingDoc && <span>{activeDoc.chunkCount} 分块</span>}
                  </div>
                )}
              </div>

              {activeDoc?.indexStatus === 'FAILED' && !savingDoc && (
                <AlertBanner className="mb-3" tone="error">
                  文档已保存，索引更新失败{activeDoc.indexError ? `（${activeDoc.indexError}）` : ''}。再次保存即可重试。
                </AlertBanner>
              )}

              {editorMode === 'edit' ? (
                <>
                  <label className="sr-only" htmlFor="kb-doc-content">Markdown 正文</label>
                  <Textarea id="kb-doc-content" className="min-h-52 flex-1 rounded-xl p-4 font-mono text-[13px] leading-6 max-lg:min-h-72"
                    value={docContent} onChange={event => setDocContent(event.target.value)}
                    placeholder="# 标题&#10;&#10;在此编写 Markdown 格式的业务规则与口径说明…" disabled={busy} />
                </>
              ) : (
                <div className="kb-preview markdown">
                  <Markdown skipHtml remarkPlugins={markdownPlugins}>{docContent || '*暂无内容*'}</Markdown>
                </div>
              )}
              <div className="action-bar">
                {activeDoc && !creatingDoc &&
                  <Button variant="danger" disabled={busy} onClick={() => void handleDeleteDoc()}>删除文档</Button>}
                <Button type="submit" disabled={busy}>
                  {savingDoc ? '正在保存并索引…' : creatingDoc ? '保存文档' : '保存并重新计算向量'}
                </Button>
              </div>
            </form>
          ) : (
            <p className="kb-empty"><FileText />选择文档查看内容，或新建文档、绑定飞书文档。</p>
          )}
        </section>
      </div>
    </Dialog>
  );
}
