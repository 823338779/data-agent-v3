import { useState, type ReactNode } from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { ArrowDown, Check, ChevronRight, CircleAlert, Clock3, GitBranch, History, Loader2 } from 'lucide-react';
import { cn } from './components/ui/cn';
import { CompressionNotice } from './CompressionNotice';
import type { Conversation, MessagePart, WorkflowNodeProgress } from './types';

type ToolPart = Extract<MessagePart, { kind: 'tool' }>;
type NodeStep = Extract<MessagePart, { kind: 'tool' | 'compression' }>;
type Visit = { node: WorkflowNodeProgress; steps: NodeStep[]; pauses: number };
export type WorkflowTrace = { lastMessageId: string; visits: Map<string, Visit> };

const workflowTitles: Record<string, string> = {
  'dbt-modeling': 'dbt 建模工作流',
  'repo-explorer': '仓库与模型探查',
  'data-explorer': '数据与口径探查',
};

const workflowNodes: Record<string, Record<string, string>> = {
  'dbt-modeling': {
    spec: '需求分析', plan: '开发规划', draft: '草稿生成', review: '人工审阅',
    discuss: '回复追问', commit: '提交草稿', confirmCommit: '确认提交结果', lookupCommit: '查询提交结果',
  },
  'repo-explorer': { explore: '探查仓库资产' },
  'data-explorer': { explore: '探查数据与口径' },
};
const recentToolCount = 4;

const statusLabels = {
  RUNNING: '执行中', WAITING: '等待回答', COMPLETED: '已完成', STOPPED: '已停止',
  FAILED: '执行失败', ITERATION_LIMIT: '已达轮次上限', INTERRUPTED: '已中断', RECORDED: '历史快照',
};

function statusLabel(node: WorkflowNodeProgress) {
  if (node.status === 'WAITING' && node.nodeId === 'review') return '等待审阅';
  return statusLabels[node.status];
}

/** 同一实例只在最近一条相关回复中展示完整过程。恢复沿用访问 ID，返工保留新的访问。 */
export function collectWorkflows(messages: Conversation['messages']) {
  const traces = new Map<string, WorkflowTrace>();
  const visits = new Map<string, Visit>();
  for (const message of messages) {
    if (message.role !== 'assistant') continue;
    for (const part of message.parts) {
      if (part.kind === 'workflow') {
        const node = part.node;
        const trace = traces.get(node.instanceId) ?? { lastMessageId: message.id, visits: new Map<string, Visit>() };
        trace.lastMessageId = message.id;
        traces.set(node.instanceId, trace);
        const visit = trace.visits.get(node.visitId) ?? { node, steps: [], pauses: 0 };
        visit.node = node;
        if (node.status === 'WAITING') visit.pauses++;
        trace.visits.set(node.visitId, visit);
        visits.set(node.visitId, visit);
      } else if (part.kind === 'compression' && part.compression.visitId) {
        visits.get(part.compression.visitId)!.steps.push(part);
      } else if (part.kind === 'tool' && part.tool.visitId) {
        const { steps } = visits.get(part.tool.visitId)!;
        // 恢复时先处理上一批未完成的调用，此时尚未发起本轮第一次模型请求。
        const resumed = part.iteration === 0 ? steps.findIndex(previous => previous.kind === 'tool'
          && previous.tool.id === part.tool.id && (previous.state === 'pending' || previous.state === 'unknown')) : -1;
        if (resumed >= 0) steps[resumed] = part;
        else steps.push(part);
      }
    }
  }
  return traces;
}

type RenderTool = (tool: ToolPart) => ReactNode;

function NodeRow({ visit, renderTool }: { visit: Visit; renderTool: RenderTool }) {
  const { node, steps, pauses } = visit;
  const tools = steps.filter(step => step.kind === 'tool');
  const compressionCount = steps.length - tools.length;
  const running = node.status === 'RUNNING';
  const waiting = node.status === 'WAITING';
  const recorded = node.status === 'RECORDED';
  const completed = node.status === 'COMPLETED';
  const [manualOpen, setManualOpen] = useState<boolean>();
  const [showEarlier, setShowEarlier] = useState(false);
  const hiddenTools = running && !showEarlier ? Math.max(0, tools.length - recentToolCount) : 0;
  const firstVisible = hiddenTools > 0 ? steps.indexOf(tools[hiddenTools - 1]) + 1 : 0;
  const open = manualOpen ?? (running || waiting || (!recorded && !completed));
  const errors = tools.filter(part => part.state === 'error').length;
  const warning = completed && errors > 0;
  const nodes = Object.hasOwn(workflowNodes, node.workflowName) ? workflowNodes[node.workflowName] : undefined;
  const name = nodes && Object.hasOwn(nodes, node.nodeId) ? nodes[node.nodeId] : undefined;
  const Icon = running ? Loader2 : waiting ? Clock3 : recorded ? History : completed && !warning ? Check : CircleAlert;
  const tone = running ? 'text-sky-700 bg-sky-50' : waiting || warning ? 'text-amber-700 bg-amber-50'
    : recorded ? 'text-zinc-600 bg-zinc-100' : completed ? 'text-emerald-700 bg-emerald-50' : 'text-red-700 bg-red-50';

  return <li className="relative pl-8 not-last:before:absolute not-last:before:top-7 not-last:before:bottom-0 not-last:before:left-2.5 not-last:before:border-l not-last:before:border-zinc-200">
    <details open={open}>
      <summary className="group flex min-h-11 list-none items-center gap-2 py-2 text-[13px]"
        onClick={event => { event.preventDefault(); setManualOpen(!open); }}>
        <span className={cn('absolute left-0 grid size-[21px] place-items-center rounded-full ring-4 ring-white', tone)}>
          <Icon className={cn('size-3.5', running && 'animate-spin')} />
        </span>
        <span className="flex min-w-0 flex-1 flex-wrap items-center gap-x-2 gap-y-0.5">
          <span className="font-medium wrap-anywhere">{name ?? node.nodeId}</span>
          {name && <span className="font-mono text-xs text-zinc-500 max-sm:hidden">{node.nodeId}</span>}
          {tools.length > 0 && <span className="text-xs text-zinc-500">{tools.length} 次工具调用</span>}
          {compressionCount > 0 && <span className="text-xs text-zinc-500">{compressionCount} 次压缩</span>}
          {errors > 0 && <span className="text-xs text-amber-700">{errors} 次调用失败</span>}
          {pauses > 0 && !waiting && <span className="text-xs text-zinc-500">暂停 {pauses} 次</span>}
        </span>
        {!recorded && <span className={cn('shrink-0 rounded-md px-2 py-0.5 text-xs', tone)}>{warning ? '已结束' : statusLabel(node)}</span>}
        <ChevronRight className={cn('size-3.5 text-zinc-500 transition-transform group-hover:text-zinc-900', open && 'rotate-90')} />
      </summary>
      {open && <div className="pb-3">
        {node.output && <div className="markdown mb-2 max-h-80 overflow-auto rounded-lg bg-zinc-50 px-3 py-2.5 text-[13px] leading-relaxed">
          <Markdown skipHtml remarkPlugins={[remarkGfm]} disallowedElements={['img']}
            components={{ a: ({ href, children }) => <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> }}>
            {node.output}
          </Markdown>
        </div>}
        {firstVisible > 0 && <button type="button" onClick={() => setShowEarlier(true)}
          className="mb-1 py-1 text-xs text-zinc-500 hover:text-zinc-900 hover:underline">显示前 {hiddenTools} 次调用</button>}
        {steps.slice(firstVisible).map((step, index) => step.kind === 'compression'
          ? <CompressionNotice key={index + firstVisible} compression={step.compression} />
          : <div key={index + firstVisible}>{renderTool(step)}</div>)}
        {!node.output && !steps.length && <p className="text-xs text-zinc-500">
          {running ? '正在执行节点…' : waiting ? '请在下方回复后继续。' : '本节点没有工具调用。'}
        </p>}
      </div>}
    </details>
  </li>;
}

export function WorkflowCard({ trace, messageId, renderTool }: {
  trace: WorkflowTrace; messageId: string; renderTool: RenderTool;
}) {
  const visits = [...trace.visits.values()];
  const last = visits.at(-1)!.node;
  const title = Object.hasOwn(workflowTitles, last.workflowName)
    ? workflowTitles[last.workflowName]
    : last.workflowName + ' 工作流';
  const id = 'workflow-' + last.instanceId;
  if (trace.lastMessageId !== messageId) {
    return <button type="button" className="trace-summary" onClick={() => {
      const card = document.getElementById(id)!;
      card.focus({ preventScroll: true });
      card.scrollIntoView({ block: 'start' });
    }}><GitBranch />{title} · 查看完整过程<ArrowDown /></button>;
  }
  const recorded = last.status === 'RECORDED';
  const count = visits.reduce((sum, visit) => sum + visit.steps.filter(step => step.kind === 'tool').length, 0);
  return <section aria-label={title} id={id} tabIndex={-1}
    className="my-2 scroll-mt-4 overflow-hidden rounded-xl border border-zinc-200 bg-white shadow-2xs">
    <header className="flex flex-wrap items-center gap-x-2 gap-y-1 border-b border-zinc-100 bg-zinc-50 px-4 py-3 text-[13px]">
      <GitBranch className="text-zinc-600" />
      <h3 className="font-semibold wrap-anywhere">{title}</h3>
      <span className="text-xs text-zinc-500">{visits.length} 个节点{!recorded && ' · ' + count + ' 次工具调用'}</span>
      <span role="status" className="ml-auto text-xs font-medium text-zinc-600">
        {last.status === 'COMPLETED' ? '已结束' : statusLabel(last)}
      </span>
    </header>
    {recorded && <p className="px-4 pt-3 text-xs leading-5 text-zinc-500">
      旧会话只保存了最后一份节点结果。工具调用见各轮「执行过程」，当时未记录所属节点。
    </p>}
    <ol className="px-4 py-1.5">
      {visits.map(visit => <NodeRow key={visit.node.visitId} visit={visit} renderTool={renderTool} />)}
    </ol>
  </section>;
}
