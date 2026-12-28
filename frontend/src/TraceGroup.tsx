import { useState } from 'react';
import type { ReactNode } from 'react';
import { Icon } from './Icons';
import type { MessagePart } from './types';

export type TracePart = Extract<MessagePart, { kind: 'reasoning' | 'tool' }>;

export type GroupedMessageBlock =
  | { kind: 'text'; key: string; part: Extract<MessagePart, { kind: 'text' }> }
  | { kind: 'trace'; key: string; items: TracePart[]; endsAtLast: boolean };

/** 将相邻的思考与工具分片归入同一组。 */
export function groupMessageParts(parts: MessagePart[]): GroupedMessageBlock[] {
  const blocks: GroupedMessageBlock[] = [];
  let traceItems: TracePart[] = [];
  let traceStart = 0;

  function flushTrace(endIndex: number) {
    if (!traceItems.length) return;
    blocks.push({
      kind: 'trace',
      key: `trace-${traceStart}-${traceItems[0].iteration}`,
      items: traceItems,
      endsAtLast: endIndex === parts.length - 1,
    });
    traceItems = [];
  }

  parts.forEach((part, index) => {
    if (part.kind === 'text') {
      flushTrace(index - 1);
      blocks.push({ kind: 'text', key: `text-${part.iteration}-${index}`, part });
    } else {
      if (!traceItems.length) traceStart = index;
      traceItems.push(part);
    }
  });
  flushTrace(parts.length - 1);
  return blocks;
}

function summarizeTrace(items: TracePart[], active: boolean): string {
  const reasoningCount = items.filter(item => item.kind === 'reasoning').length;
  const toolCount = items.filter(item => item.kind === 'tool').length;
  const segments: string[] = [];
  if (reasoningCount > 0) segments.push(`${reasoningCount} 步思考`);
  if (toolCount > 0) segments.push(`${toolCount} 次工具调用`);
  const detail = segments.join('、');
  if (active) {
    const last = items[items.length - 1];
    const verb = last.kind === 'reasoning' ? '正在思考' : '正在执行工具';
    return detail ? `${verb} · ${detail}` : verb;
  }
  return detail ? `执行过程 · ${detail}` : '执行过程';
}

export function TraceGroup({
  items,
  active,
  hasPendingAskUser,
  children,
}: {
  items: TracePart[];
  active: boolean;
  hasPendingAskUser: boolean;
  children: ReactNode;
}) {
  const [manualOpen, setManualOpen] = useState<boolean | null>(null);
  const open = manualOpen ?? (active || hasPendingAskUser);
  const summary = summarizeTrace(items, active);

  return (
    <details className={active ? 'trace-group trace-group-active' : 'trace-group'} open={open}>
      <summary
        className="trace-group-summary"
        onClick={event => {
          event.preventDefault();
          setManualOpen(!open);
        }}
      >
        {active ? <span className="activity-dot" /> : null}
        <span className="trace-group-label">{summary}</span>
        <Icon name="chevron" className="trace-chevron" />
      </summary>
      <div className="trace-group-body">{children}</div>
    </details>
  );
}
