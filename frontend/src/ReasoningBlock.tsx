import { useState } from 'react';
import { ChevronRight, Lightbulb, Loader2 } from 'lucide-react';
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
    <details open={open}>
      <summary
        className="trace-summary"
        onClick={event => {
          event.preventDefault();
          setManualOpen(!open);
        }}
      >
        {active ? <Loader2 className="animate-spin" /> : <Lightbulb />}
        <span>{active ? '正在思考' : '思考过程'}</span>
        <ChevronRight />
      </summary>
      <div className="trace-body max-h-80 overflow-auto text-[13px] leading-relaxed wrap-anywhere whitespace-pre-wrap text-zinc-600">
        {part.text}
      </div>
    </details>
  );
}
