import { useEffect, useState, type FormEvent } from 'react';
import { ArrowUpRight, Check, ChevronDown, GitBranch, Loader2, LockKeyhole, Plus } from 'lucide-react';
import { apiJson } from './api';
import type { BranchChoice } from './types';
import { AlertBanner } from './components/ui/AlertBanner';
import { Button } from './components/ui/Button';
import { Input } from './components/ui/Input';
import { Popover, PopoverContent, PopoverTrigger } from './components/ui/Popover';

type BranchPage = { repository: string; data: { branches: string[]; nextPage?: number } };
type Props = {
  binding?: BranchChoice;
  pending?: BranchChoice;
  locked: boolean;
  disabled: boolean;
  onSelect: (choice: BranchChoice) => void;
  onOpenSettings: () => void;
};

const endpoint = '/api/account/repository/branches';
const DEFAULT_BRANCH = 'main';

async function loadBranches(signal: AbortSignal) {
  const first = await apiJson<BranchPage>(endpoint + '?page=1', { signal });
  const branches = [...first.data.branches];
  let page = first.data.nextPage;
  while (page) {
    const result = await apiJson<BranchPage>(endpoint + '?page=' + page, { signal });
    branches.push(...result.data.branches);
    page = result.data.nextPage;
  }
  return { repositoryName: first.repository, branches };
}

export default function GitBranchPicker({ binding, pending, locked, disabled, onSelect, onOpenSettings }: Props) {
  const [open, setOpen] = useState(false);
  const [list, setList] = useState<Awaited<ReturnType<typeof loadBranches>>>();
  const [creating, setCreating] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const current = binding ?? pending;
  const label = current?.branchName ?? (locked ? '未绑定分支' : DEFAULT_BRANCH);

  useEffect(() => {
    if (!open || locked || disabled) return;
    const controller = new AbortController();
    setList(undefined); setError(''); setCreating(false);
    void loadBranches(controller.signal).then(setList).catch(failure => {
      if (!controller.signal.aborted) setError(failure.message);
    });
    return () => controller.abort();
  }, [open, locked, disabled]);

  if (locked) return <Button variant="ghost" size="sm" disabled
    title={current ? `${current.repositoryName} / ${label} · 分支已锁定，切换分支请新建对话` : '此对话未绑定分支，选择分支请新建对话'}
    className="min-w-0 shrink rounded-full border border-zinc-200 bg-zinc-100 text-zinc-800 disabled:opacity-100">
    <GitBranch className="size-3.5" /><span className="truncate">{label}</span>{current && <LockKeyhole className="size-3" />}
  </Button>;

  function select(choice: BranchChoice) {
    onSelect(choice);
    setOpen(false);
  }

  async function create(event: FormEvent<HTMLFormElement>, repositoryName: string) {
    event.preventDefault();
    event.stopPropagation();
    const fields = new FormData(event.currentTarget);
    setSaving(true); setError('');
    try {
      select(await apiJson<BranchChoice>(endpoint, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ repositoryName, baseBranch: fields.get('baseBranch'), branchName: fields.get('branchName') }),
      }));
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '创建分支失败。');
    } finally {
      setSaving(false);
    }
  }

  return <Popover modal open={open && !disabled} onOpenChange={next => { if (!saving) setOpen(next); }}>
    <PopoverTrigger asChild>
      <Button variant="ghost" size="sm" disabled={disabled}
        className="min-w-0 shrink rounded-full border border-zinc-200 hover:border-zinc-300 data-[state=open]:bg-zinc-100">
        <GitBranch className="size-3.5" /><span className="truncate">{label}</span><ChevronDown className="size-3.5" />
      </Button>
    </PopoverTrigger>
    <PopoverContent aria-label="Git 分支" className="w-80 space-y-2">
      <div className="flex items-center justify-between gap-2">
        <strong className="truncate font-semibold" title={list?.repositoryName}>{list?.repositoryName ?? 'Git 分支'}</strong>
        <Button variant="ghost" size="sm" disabled={saving} onClick={() => { setOpen(false); onOpenSettings(); }}>
          去账号设置<ArrowUpRight className="size-3.5" />
        </Button>
      </div>
      <p className="text-xs leading-relaxed text-zinc-500">默认使用 main 分支。发出第一条消息后分支将锁定，无法更改。</p>
      {!list && !error && <div role="status" className="flex items-center gap-2 py-2 text-zinc-500">
        <Loader2 className="animate-spin" />正在加载分支…
      </div>}
      {error && <AlertBanner tone="error">{error}</AlertBanner>}
      {list && creating && <form className="space-y-3" onSubmit={event => void create(event, list.repositoryName)}>
        <label className="block space-y-1 text-xs">基准分支
          <select name="baseBranch" required defaultValue="" className="field-control h-9" disabled={saving}>
            <option value="" disabled>请选择基准分支</option>
            {list.branches.map(name => <option key={name}>{name}</option>)}
          </select>
        </label>
        <label className="block space-y-1 text-xs">新分支名称
          <Input name="branchName" autoFocus required autoComplete="off" spellCheck={false} disabled={saving} placeholder="feat/orders" />
        </label>
        <div className="flex justify-end gap-2">
          <Button variant="ghost" size="sm" disabled={saving} onClick={() => { setCreating(false); setError(''); }}>取消</Button>
          <Button type="submit" size="sm" disabled={saving}>{saving && <Loader2 className="animate-spin" />}创建并选择</Button>
        </div>
      </form>}
      {list && !creating && <>
        <div className="max-h-52 space-y-1 overflow-y-auto">
          {list.branches.map(branchName => {
            const selected = branchName === label;
            return <Button key={branchName} variant="ghost" aria-pressed={selected}
              className="h-auto min-h-9 w-full justify-between px-2.5 py-2 text-left text-[13px] whitespace-normal wrap-anywhere aria-pressed:bg-zinc-100 aria-pressed:text-zinc-900"
              onClick={() => select({ repositoryName: list.repositoryName, branchName })}>
              <span>{branchName}</span>{selected && <Check className="size-4 shrink-0" />}
            </Button>;
          })}
        </div>
        {list.branches.length > 0
          ? <Button variant="secondary" size="sm" className="w-full" onClick={() => setCreating(true)}><Plus />新建分支</Button>
          : <p className="text-xs text-zinc-500">仓库没有可用的基准分支。</p>}
      </>}
    </PopoverContent>
  </Popover>;
}
