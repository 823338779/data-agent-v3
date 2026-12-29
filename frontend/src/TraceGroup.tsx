import { useState } from 'react';
import type { ReactNode } from 'react';
import { ChevronRight, ListTree, Loader2 } from 'lucide-react';
import type { MessagePart } from './types';

export type TracePart = Extract<MessagePart, { kind: 'reasoning' | 'tool' }>;

export type GroupedMessageBlock =
  | { kind: 'text'; key: string; part: Extract<MessagePart, { kind: 'text' }> }
  | { kind: 'compression'; key: string; part: Extract<MessagePart, { kind: 'compression' }> }
  | { kind: 'workflow'; key: string; instanceId: string }
  | { kind: 'trace'; key: string; items: TracePart[]; endsAtLast: boolean };

/** 将相邻的思考与工具分片归入同一组。 */
export function groupMessageParts(parts: MessagePart[]): GroupedMessageBlock[] {
  const blocks: GroupedMessageBlock[] = [];
  const workflows = new Set<string>();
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
    if (part.kind === 'workflow') {
      flushTrace(index - 1);
      const { instanceId } = part.node;
      if (!workflows.has(instanceId)) {
        workflows.add(instanceId);
        blocks.push({ kind: 'workflow', key: 'workflow-' + instanceId, instanceId });
      }
    } else if (part.kind === 'compression') {
      if (part.compression.visitId) return;
      flushTrace(index - 1);
      blocks.push({ kind: 'compression', key: 'compression-' + part.iteration, part });
    } else if (part.kind === 'tool' && part.tool.visitId) {
      // 节点内的工具只在工作流卡片中展示。
      return;
    } else if (part.kind === 'text') {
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
    <details open={open}>
      <summary
        className="trace-summary"
        onClick={event => {
          event.preventDefault();
          setManualOpen(!open);
        }}
      >
        {active ? <Loader2 className="animate-spin" /> : <ListTree />}
        <span>{summary}</span>
        <ChevronRight />
      </summary>
      <div className="trace-body">{children}</div>
    </details>
  );
}
