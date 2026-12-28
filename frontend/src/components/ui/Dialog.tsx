import { useRef } from 'react';
import type { ReactNode } from 'react';
import * as Radix from '@radix-ui/react-dialog';
import { X } from 'lucide-react';
import { Button } from './Button';
import { cn } from './cn';

export const DialogTitle = Radix.Title;

export function Dialog({ className, onClose, children }: {
  className: string; onClose: () => void; children: ReactNode;
}) {
  const opener = useRef<HTMLElement | null>(null);
  return <Radix.Root open onOpenChange={open => { if (!open) onClose(); }}>
    <Radix.Portal>
      <Radix.Overlay className="fixed inset-0 z-40 bg-zinc-950/25 backdrop-blur-[1px]" />
      <Radix.Content aria-describedby={undefined}
        onOpenAutoFocus={() => { opener.current = document.activeElement as HTMLElement; }}
        onCloseAutoFocus={() => opener.current?.focus()}
        className={cn('surface-enter fixed inset-0 z-50 m-auto flex w-[calc(100%-2rem)] flex-col overflow-hidden rounded-2xl border border-zinc-200 bg-white shadow-xl outline-none', className)}>
        {children}
      </Radix.Content>
    </Radix.Portal>
  </Radix.Root>;
}

export function DialogClose({ label, className }: { label: string; className?: string }) {
  return <Radix.Close asChild>
    <Button variant="ghost" size="icon" className={className} aria-label={label}><X className="size-4.5" /></Button>
  </Radix.Close>;
}
