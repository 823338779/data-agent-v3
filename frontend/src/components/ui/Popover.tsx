import type { ComponentProps } from 'react';
import * as Radix from '@radix-ui/react-popover';
import { cn } from './cn';

export const Popover = Radix.Root;
export const PopoverTrigger = Radix.Trigger;

export function PopoverContent({ className, ...props }: ComponentProps<typeof Radix.Content>) {
  return <Radix.Portal>
    <Radix.Content side="top" align="start" sideOffset={8} collisionPadding={12}
      className={cn('surface-enter z-30 max-h-(--radix-popover-content-available-height) max-w-[calc(100vw-1.5rem)] overflow-y-auto rounded-xl border border-zinc-200 bg-white p-3 shadow-lg outline-none', className)}
      {...props} />
  </Radix.Portal>;
}
