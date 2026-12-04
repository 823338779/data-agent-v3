type IconName = 'plus' | 'message' | 'menu' | 'close' | 'arrow' | 'down' | 'copy' | 'check' | 'refresh' | 'tool' | 'stop' | 'chevron' | 'alert';

const paths: Record<IconName, string> = {
  plus: 'M12 5v14M5 12h14',
  message: 'M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H9l-6 3V6a2 2 0 0 1 2-2Z',
  menu: 'M4 6h16M4 12h16M4 18h16',
  close: 'm6 6 12 12M6 18 18 6',
  arrow: 'M12 19V5m-6 6 6-6 6 6',
  down: 'M12 5v14m-6-6 6 6 6-6',
  copy: 'M9 9h11v12H9zM5 15H3V3h12v2',
  check: 'm5 12 4 4L19 6',
  refresh: 'M20 7v5h-5M4 17v-5h5M5.1 7a8 8 0 0 1 13.2-2L20 8M4 16l1.7 3A8 8 0 0 0 18.9 17',
  tool: 'm14.5 6.5 3 3 3-3a6 6 0 0 1-7.7 7.7l-6.6 6.6a2.1 2.1 0 0 1-3-3l6.6-6.6a6 6 0 0 1 7.7-7.7l-3 3Z',
  stop: 'M7 7h10v10H7z',
  chevron: 'm9 5 7 7-7 7',
  alert: 'M12 8v5m0 3h.01M10.3 4.5 2.6 18a2 2 0 0 0 1.7 3h15.4a2 2 0 0 0 1.7-3L13.7 4.5a2 2 0 0 0-3.4 0Z',
};

export function Icon({ name, className = '' }: { name: IconName; className?: string }) {
  return <svg className={`icon ${className}`} width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d={paths[name]} /></svg>;
}

export function AgentMark({ className = '' }: { className?: string }) {
  return <svg className={`agent-mark ${className}`} width="28" height="28" viewBox="0 0 28 28" fill="none" aria-hidden="true"><path d="M5 11V5h6M17 5h6v6M23 17v6h-6M11 23H5v-6M10 14h8M14 10v8" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" /></svg>;
}
