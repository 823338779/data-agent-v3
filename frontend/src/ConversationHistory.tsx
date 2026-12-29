import { useEffect, useId, useState } from 'react';
import { ChevronRight, GitBranch, MessageSquare, MessagesSquare } from 'lucide-react';
import { cn } from './components/ui/cn';
import type { Conversation } from './types';

type Props = {
  conversations: Conversation[];
  selectedId: string;
  onSelect: (conversation: Conversation) => void;
};

function isReplying(conversation: Conversation) {
  const last = conversation.messages.at(-1);
  return last?.role === 'assistant' && last.state === 'streaming';
}

function ReplyIndicator() {
  return <span className="size-1.5 shrink-0 animate-pulse rounded-full bg-emerald-500" role="img" aria-label="正在回复" />;
}

function BranchGroup({ name, showRepository, conversations, selectedId, onSelect }:
  Props & { name: string; showRepository: boolean }) {
  const [expanded, setExpanded] = useState(true);
  const listId = useId();
  const branch = conversations[0].gitBranch;
  const activeId = conversations.find(item => item.id === selectedId)?.id;
  const showGroupReply = !expanded && conversations.some(isReplying);

  // 新会话锁定分支或浏览器回退时，让选中的对话可见。
  useEffect(() => {
    if (activeId) setExpanded(true);
  }, [activeId]);

  return <li>
    <button type="button" aria-expanded={expanded} aria-controls={listId}
      title={name} aria-label={`${name}，${conversations.length} 个对话${showGroupReply ? '，正在回复' : ''}`}
      className={cn('flex min-h-8 w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-xs font-medium text-zinc-600 transition-colors hover:bg-zinc-200/50',
        activeId && 'text-zinc-900', activeId && !expanded && 'bg-zinc-200/60')}
      onClick={() => setExpanded(!expanded)}>
      {branch ? <GitBranch className="size-3.5" /> : <MessagesSquare className="size-3.5" />}
      <span className="min-w-0 flex-1">
        <span className="block truncate">{branch?.branchName ?? name}</span>
        {branch && showRepository && <span className="block truncate text-[11px] font-normal text-zinc-500">{branch.repositoryName}</span>}
      </span>
      {showGroupReply && <ReplyIndicator />}
      <span className="text-[11px] text-zinc-500 tabular-nums">{conversations.length}</span>
      <ChevronRight className={cn('size-3.5 text-zinc-500 transition-transform', expanded && 'rotate-90')} />
    </button>
    <ul id={listId} aria-label={name} hidden={!expanded} className="mt-0.5 ml-[15px] space-y-0.5 border-l border-zinc-200 pl-1.5">
      {conversations.map(item => <li key={item.id}>
        <button type="button" className="nav-item gap-2 px-2 py-1.5" aria-current={item.id === selectedId ? 'page' : undefined}
          onClick={() => onSelect(item)} title={item.title}>
          <MessageSquare className="size-3.5 text-zinc-500" />
          <span className="flex-1 truncate">{item.title}</span>
          {isReplying(item) && <ReplyIndicator />}
        </button>
      </li>)}
    </ul>
  </li>;
}

export default function ConversationHistory({ conversations, selectedId, onSelect }: Props) {
  const groups = new Map<string, Conversation[]>();
  const repositories = new Set<string>();
  for (const item of conversations) {
    const branch = item.gitBranch;
    if (branch) repositories.add(branch.repositoryName);
    const name = branch ? `${branch.repositoryName} / ${branch.branchName}` : '未绑定分支';
    const group = groups.get(name);
    if (group) group.push(item);
    else groups.set(name, [item]);
  }
  return <ul className="space-y-2 overflow-y-auto p-0.5 pb-4">
    {Array.from(groups, ([name, items]) => <BranchGroup key={name} name={name} showRepository={repositories.size > 1}
      conversations={items} selectedId={selectedId} onSelect={onSelect} />)}
  </ul>;
}
