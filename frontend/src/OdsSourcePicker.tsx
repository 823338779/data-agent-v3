import { useEffect, useRef, useState } from 'react';
import { listOdsSources } from './odsApi';
import type { OdsSourceView } from './odsApi';
import type { OdsBinding } from './types';
import { Icon } from './Icons';

export type OdsChoice = Pick<OdsSourceView, 'id' | 'name' | 'schema' | 'scopeVersion'>;

type Props = {
  binding?: OdsBinding;
  pending?: OdsChoice;
  disabled: boolean;
  revision: number;
  onSelect: (source?: OdsChoice) => void;
  onOpenSettings: () => void;
  onNewSession: (source: OdsChoice) => void;
};

export default function OdsSourcePicker({ binding, pending, disabled, revision, onSelect, onOpenSettings, onNewSession }: Props) {
  const container = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const [choices, setChoices] = useState<OdsChoice[]>();
  const [switchTo, setSwitchTo] = useState<OdsChoice>();
  const [error, setError] = useState('');
  const current = binding && !binding.invalid ? binding : pending;
  const label = binding?.invalid ? '原数据源已变更或删除'
    : current ? `${current.name} / ${current.schema}` : '未选择 ODS';

  useEffect(() => {
    if (!open || disabled) return;
    const controller = new AbortController();
    setChoices(undefined); setError(''); setSwitchTo(undefined);
    void listOdsSources(controller.signal).then(items => {
      if (!controller.signal.aborted) setChoices(items.map(({ id, name, schema, scopeVersion }) => ({ id, name, schema, scopeVersion })));
    }).catch(() => { if (!controller.signal.aborted) setError('暂时无法加载数据源。可继续普通对话。'); });
    function closeOutside(event: PointerEvent) {
      if (!container.current?.contains(event.target as Node)) setOpen(false);
    }
    document.addEventListener('pointerdown', closeOutside);
    return () => { controller.abort(); document.removeEventListener('pointerdown', closeOutside); };
  }, [open, disabled, revision]);

  function close() {
    setOpen(false);
    trigger.current?.focus();
  }

  return <div className="ods-picker" ref={container}
    onBlur={event => { if (event.relatedTarget && !container.current?.contains(event.relatedTarget)) setOpen(false); }}
    onKeyDown={event => { if (event.key === 'Escape') { event.preventDefault(); close(); } }}>
    <button className={current ? 'ods-trigger has-source' : 'ods-trigger'} type="button" ref={trigger}
      aria-expanded={open && !disabled} disabled={disabled} title={label} onClick={() => setOpen(!open)}>
      <span>{label}</span><Icon name="down" />
    </button>
    {open && !disabled && <section className="ods-menu" aria-label="选择 ODS 数据源">
      <div className="settings-heading"><strong>ODS 数据源</strong>
        <button type="button" className="text-button" onClick={() => { close(); onOpenSettings(); }}>去账号设置</button>
      </div>
      <p>仅可读取所选 schema 的原生表。有限查询结果会发送给当前模型，并保留在会话历史中。</p>
      {error && <p role="alert">{error}</p>}
      {!choices && !error && <p role="status">正在加载…</p>}
      {choices?.length === 0 && <p>还没有数据源，请在账号设置中添加。</p>}
      {choices?.map(source => {
        const selected = binding ? !binding.invalid && source.id === binding.dataSourceId && source.scopeVersion === binding.scopeVersion
          : source.id === pending?.id;
        return <button className="ods-option" type="button" key={source.id} aria-pressed={selected} onClick={() => {
          if (binding && !selected) { setSwitchTo(source); return; }
          if (!binding) onSelect(source);
          close();
        }}>{source.name} / {source.schema}</button>;
      })}
      {pending && !binding && <button type="button" className="text-button" onClick={() => { onSelect(); close(); }}>取消选择</button>}
      {switchTo && <div className="ods-switch">
        <p>改用 {switchTo.name} / {switchTo.schema} 需要新建会话。原会话与草稿会保留。</p>
        <button type="button" className="primary-button" onClick={() => { close(); onNewSession(switchTo); }}>用此数据源新建会话</button>
      </div>}
    </section>}
  </div>;
}
