import { useEffect, useEffectEvent, useRef, useState } from 'react';
import { listOdsSources } from './odsApi';
import type { OdsSourceView } from './odsApi';
import type { OdsBinding } from './types';
import { ArrowUpRight, Check, ChevronDown, Database, Loader2 } from 'lucide-react';
import { AlertBanner } from './components/ui/AlertBanner';
import { Button } from './components/ui/Button';
import { cn } from './components/ui/cn';
import { Popover, PopoverContent, PopoverTrigger } from './components/ui/Popover';

export type OdsChoice = Pick<OdsSourceView, 'id' | 'name' | 'schema' | 'scopeVersion'>;

type Props = {
  binding?: OdsBinding;
  pending?: OdsChoice;
  autoSelectFirst: boolean;
  disabled: boolean;
  revision: number;
  onSelect: (source: OdsChoice | null | undefined) => void;
  onOpenSettings: () => void;
  onNewSession: (source: OdsChoice) => void;
};

export default function OdsSourcePicker({ binding, pending, autoSelectFirst, disabled, revision, onSelect, onOpenSettings, onNewSession }: Props) {
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const [choices, setChoices] = useState<OdsChoice[]>();
  const [switchTo, setSwitchTo] = useState<OdsChoice>();
  const [error, setError] = useState('');
  const current = binding && !binding.invalid ? binding : pending;
  const label = autoSelectFirst ? '正在加载上游数据源…' : binding?.invalid ? '上游数据源已变更或删除'
    : current ? `${current.name} / ${current.schema}` : '未选择上游数据源';

  const loadSources = open || autoSelectFirst;
  const selectDefault = useEffectEvent((source?: OdsChoice) => {
    if (autoSelectFirst) onSelect(source);
  });

  useEffect(() => {
    if (!loadSources || disabled) return;
    const controller = new AbortController();
    setChoices(undefined); setError(''); setSwitchTo(undefined);
    void listOdsSources(controller.signal).then(items => {
      if (controller.signal.aborted) return;
      const sources = items.map(({ id, name, schema, scopeVersion }) => ({ id, name, schema, scopeVersion }));
      setChoices(sources);
      selectDefault(sources[0]);
    }).catch(() => {
      if (controller.signal.aborted) return;
      setError('暂时无法加载上游数据源。可继续普通对话。');
      selectDefault();
    });
    return () => controller.abort();
  }, [loadSources, disabled, revision]);

  return <Popover open={open && !disabled} onOpenChange={setOpen}>
    <PopoverTrigger asChild>
      <Button ref={trigger} variant="ghost" size="sm" disabled={disabled} title={label}
        className={cn('min-w-0 shrink rounded-full border border-zinc-200 hover:border-zinc-300 data-[state=open]:bg-zinc-100',
          current && 'border-zinc-300 bg-zinc-100 text-zinc-900',
          binding?.invalid && 'border-amber-200 bg-amber-50 text-amber-800')}>
        <Database className="size-3.5" /><span className="truncate">{label}</span><ChevronDown className="size-3.5" />
      </Button>
    </PopoverTrigger>
    <PopoverContent aria-label="选择上游数据源" className="w-80 space-y-2">
      <div className="flex items-center justify-between">
        <strong className="font-semibold">上游数据源</strong>
        <Button variant="ghost" size="sm" onClick={() => {
          trigger.current?.focus();
          setOpen(false);
          onOpenSettings();
        }}>去账号设置<ArrowUpRight className="size-3.5" /></Button>
      </div>
      <p className="text-xs leading-relaxed text-zinc-500">选择后，助手可按数据库账号权限直接执行 SQL，包括跨库查询、修改或删除原始业务表。结果会发送给当前模型，并保留在会话历史中。</p>
      {error && <AlertBanner tone="error">{error}</AlertBanner>}
      {!choices && !error && <div role="status" className="flex items-center gap-2 py-2 text-zinc-500">
        <Loader2 className="animate-spin" />正在加载…
      </div>}
      {choices?.length === 0 && <p className="rounded-lg bg-zinc-50 p-3 text-[13px] text-zinc-600">还没有数据源，请在账号设置中添加。</p>}
      <div className="max-h-52 space-y-1 overflow-y-auto">
        {choices?.map(source => {
          const selected = binding ? !binding.invalid && source.id === binding.dataSourceId && source.scopeVersion === binding.scopeVersion
            : source.id === pending?.id;
          return <Button variant="ghost" key={source.id} aria-pressed={selected}
            className="h-auto min-h-9 w-full justify-between px-2.5 py-2 text-left text-[13px] whitespace-normal aria-pressed:bg-zinc-100 aria-pressed:text-zinc-900"
            onClick={() => {
              if (binding && !selected) { setSwitchTo(source); return; }
              if (!binding) onSelect(source);
              setOpen(false);
            }}>
            <span className="wrap-anywhere">{source.name} / {source.schema}</span>{selected && <Check />}
          </Button>;
        })}
      </div>
      {pending && !binding && <Button size="sm" variant="ghost" onClick={() => { onSelect(null); setOpen(false); }}>取消选择</Button>}
      {switchTo && <AlertBanner>
        改用 {switchTo.name} / {switchTo.schema} 需要新建会话。原会话与草稿会保留。
        <div className="mt-2">
          <Button size="sm" onClick={() => { setOpen(false); onNewSession(switchTo); }}>用此数据源新建会话</Button>
        </div>
      </AlertBanner>}
    </PopoverContent>
  </Popover>;
}
