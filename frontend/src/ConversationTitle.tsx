import { useState } from 'react';
import type { FormEvent } from 'react';
import { renameConversation } from './history';

export default function ConversationTitle({ sessionId, title, canRename, onRenamed }: {
  sessionId: string;
  title: string;
  canRename: boolean;
  onRenamed: (sessionId: string, title: string) => void;
}) {
  const [draft, setDraft] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string>();

  function cancel() {
    setDraft(null);
    setError(undefined);
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const next = draft?.trim();
    if (!next || saving) return;
    if (next === title) {
      cancel();
      return;
    }
    setSaving(true);
    setError(undefined);
    try {
      const saved = await renameConversation(sessionId, next);
      onRenamed(sessionId, saved);
      cancel();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '无法保存标题，请重试。');
    } finally {
      setSaving(false);
    }
  }

  if (draft === null) {
    return <><h1>{title}</h1>{canRename && <button className="text-button rename-title" type="button"
      onClick={() => setDraft(title)}>重命名</button>}</>;
  }

  return <form className="title-editor" onSubmit={event => void save(event)} onKeyDown={event => {
    if (event.key === 'Escape' && !saving) cancel();
  }}>
    <input autoFocus type="text" aria-label="会话标题" value={draft} maxLength={100} required
      readOnly={saving} onChange={event => setDraft(event.target.value)} />
    <button className="text-button" type="submit" disabled={saving || !draft.trim()}>保存</button>
    <button className="text-button" type="button" disabled={saving} onClick={cancel}>取消</button>
    {error && <span role="alert">{error}</span>}
  </form>;
}
