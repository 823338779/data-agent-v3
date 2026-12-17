import { useState } from 'react';
import { Icon } from './Icons';
import type { MessagePart } from './types';

export function ReasoningBlock({
  part,
  active,
}: {
  part: Extract<MessagePart, { kind: 'reasoning' }>;
  active: boolean;
}) {
  const [manualOpen, setManualOpen] = useState<boolean | null>(null);
  const open = manualOpen ?? active;

  return (
    <details className={active ? 'trace-step reasoning-block reasoning-active' : 'trace-step reasoning-block'} open={open}>
      <summary
        className="trace-summary"
        onClick={event => {
          event.preventDefault();
          setManualOpen(!open);
        }}
      >
        {active ? <span className="activity-dot" /> : null}
        <span className="reasoning-label">{active ? '正在思考' : '思考过程'}</span>
        <Icon name="chevron" className="trace-chevron" />
      </summary>
      <div className="reasoning-body">{part.text}</div>
    </details>
  );
}
