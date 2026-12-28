import type { ComponentProps } from 'react';
import { cn } from './cn';

const variants = {
  primary: 'bg-zinc-900 text-white shadow-2xs hover:bg-zinc-800 disabled:bg-zinc-200 disabled:text-zinc-400',
  secondary: 'border border-zinc-200 bg-white text-zinc-800 shadow-2xs hover:border-zinc-300 hover:bg-zinc-50 disabled:opacity-50',
  ghost: 'bg-transparent text-zinc-600 hover:bg-zinc-100 hover:text-zinc-900 disabled:opacity-50',
  danger: 'border border-red-200 bg-white text-red-600 hover:border-red-300 hover:bg-red-50 disabled:opacity-50',
  'danger-solid': 'bg-red-600 text-white hover:bg-red-700 disabled:opacity-50',
};

const sizes = {
  sm: 'h-8 gap-1.5 px-2.5 text-xs',
  md: 'h-9 gap-2 px-3.5 text-sm',
  lg: 'h-10 gap-2 px-4 text-sm',
  icon: 'size-8 p-0',
};

type Props = ComponentProps<'button'> & { variant?: keyof typeof variants; size?: keyof typeof sizes };

export function Button({ variant = 'primary', size = 'md', type = 'button', className, ...props }: Props) {
  return <button type={type} className={cn(
    'inline-flex shrink-0 items-center justify-center rounded-lg font-medium whitespace-nowrap transition-colors disabled:pointer-events-none',
    variants[variant], sizes[size], className,
  )} {...props} />;
}
