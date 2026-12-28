export function Brand() {
  return <span className="inline-flex items-center gap-2.5 text-xl font-semibold tracking-tight">
    <span className="grid size-9 place-items-center rounded-xl bg-zinc-900 text-white"><AgentMark /></span>
    ReAct.
  </span>;
}

export function AgentMark({ className = '' }: { className?: string }) {
  return <svg className={`agent-mark ${className}`} width="28" height="28" viewBox="0 0 28 28" fill="none" aria-hidden="true"><path d="M5 11V5h6M17 5h6v6M23 17v6h-6M11 23H5v-6M10 14h8M14 10v8" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" /></svg>;
}
