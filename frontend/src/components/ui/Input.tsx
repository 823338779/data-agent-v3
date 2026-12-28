import type { ComponentProps } from 'react';
import { cn } from './cn';

export function Input({ className, ...props }: ComponentProps<'input'>) {
  return <input className={cn('field-control h-9', className)} {...props} />;
}
