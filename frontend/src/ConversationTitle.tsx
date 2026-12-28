import { useState } from 'react';
import type { FormEvent } from 'react';
import { Pencil } from 'lucide-react';
import { AlertBanner } from './components/ui/AlertBanner';
import { Button } from './components/ui/Button';
import { Input } from './components/ui/Input';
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
    return <>
      <h1 className="truncate text-sm font-semibold" title={title}>{title}</h1>
      {canRename && <Button variant="ghost" size="icon" title="重命名" aria-label="重命名" onClick={() => setDraft(title)}>
        <Pencil className="size-3.5" />
      </Button>}
    </>;
  }

  return <form className="flex min-w-0 flex-1 flex-wrap items-center gap-1.5" onSubmit={event => void save(event)} onKeyDown={event => {
    if (event.key === 'Escape' && !event.nativeEvent.isComposing && !saving) cancel();
  }}>
    <Input autoFocus className="h-8 max-w-sm flex-1" type="text" aria-label="会话标题" value={draft} maxLength={100}
      required readOnly={saving} onChange={event => setDraft(event.target.value)} />
    <Button size="sm" type="submit" disabled={saving || !draft.trim()}>保存</Button>
    <Button size="sm" variant="ghost" disabled={saving} onClick={cancel}>取消</Button>
    {error && <AlertBanner className="basis-full" tone="error">{error}</AlertBanner>}
  </form>;
}
