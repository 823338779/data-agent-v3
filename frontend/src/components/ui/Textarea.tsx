import type { ComponentProps } from 'react';
import { cn } from './cn';

export function Textarea({ className, ...props }: ComponentProps<'textarea'>) {
  return <textarea className={cn('field-control resize-none py-2.5 leading-relaxed', className)} {...props} />;
}
