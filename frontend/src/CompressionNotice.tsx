import { CircleAlert, FoldVertical, Loader2 } from 'lucide-react';
import { cn } from './components/ui/cn';
import type { ContextCompression } from './types';

const labels = {
  RUNNING: '正在压缩上下文',
  COMPLETED: '已压缩上下文',
  FAILED: '上下文压缩失败，沿用原上下文',
  INTERRUPTED: '上下文压缩已中断',
};

export function CompressionNotice({ compression }: { compression: ContextCompression }) {
  const { status, messageCount, tokensBefore, tokensAfter, durationMs } = compression;
  const running = status === 'RUNNING';
  const warning = status === 'FAILED' || status === 'INTERRUPTED';
  const Icon = running ? Loader2 : warning ? CircleAlert : FoldVertical;
  return <div role="status" aria-label="上下文压缩"
    className="flex flex-wrap items-center gap-x-2 gap-y-1 py-1.5 text-xs text-zinc-500">
    <span className={cn('inline-flex items-center gap-2 text-[13px] text-zinc-700',
      running && 'text-sky-700', warning && 'text-amber-700')}>
      <Icon className={cn('size-3.5 shrink-0', running && 'animate-spin')} />
      {labels[status]}
    </span>
    <span>{messageCount} 条消息</span>
    <span className="tabular-nums">约 {tokensBefore.toLocaleString('zh-CN')}
      {tokensAfter !== null && ' → ' + tokensAfter.toLocaleString('zh-CN')} tokens</span>
    {durationMs !== null && <span className="font-mono tabular-nums">{durationMs} ms</span>}
  </div>;
}
