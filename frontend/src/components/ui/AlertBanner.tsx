import type { ReactNode } from 'react';
import { CircleAlert, CircleCheck, Info, TriangleAlert } from 'lucide-react';
import { cn } from './cn';

const tones = {
  info: { icon: Info, color: 'border-zinc-200 bg-zinc-50 text-zinc-700' },
  success: { icon: CircleCheck, color: 'border-emerald-200 bg-emerald-50 text-emerald-800' },
  warning: { icon: TriangleAlert, color: 'border-amber-200 bg-amber-50 text-amber-800' },
  error: { icon: CircleAlert, color: 'border-red-200 bg-red-50 text-red-700' },
};

export function AlertBanner({ tone = 'info', className, children }: {
  tone?: keyof typeof tones; className?: string; children: ReactNode;
}) {
  const { icon: Icon, color } = tones[tone];
  return <div role={tone === 'error' ? 'alert' : 'status'}
    className={cn('flex items-start gap-2 rounded-lg border px-3 py-2.5 text-[13px] leading-5 wrap-anywhere', color, className)}>
    <Icon className="mt-0.5" />
    <div className="min-w-0 flex-1">{children}</div>
  </div>;
}
