import { createContext, isValidElement, useContext, useState } from 'react';
import type { ComponentProps, PropsWithChildren } from 'react';
import type { ExtraProps } from 'react-markdown';
import type { AssistantMessage } from './types';
import { Button } from './components/ui/Button';

export const ReplyMarkdownContext = createContext<{ text: string; state: AssistantMessage['state'] }>({
  text: '', state: 'streaming',
});

const previewHead = `<!doctype html>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' https://cdn.jsdelivr.net/npm/@tailwindcss/browser@4.1.18/dist/index.global.js; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
<meta name="referrer" content="no-referrer">
`;

/** 模型有时用无属性的 <iframe> 包裹预览。只转换独立的块，保留 Markdown 代码示例。 */
export function normalizeIframeBlocks(text: string) {
  if (!/<iframe>/i.test(text)) return text;

  // 保证 HTML 中的代码围栏不会提前结束预览。
  let previewFence = '~~~';
  for (const [marker] of text.matchAll(/~{3,}/g)) {
    if (marker.length >= previewFence.length) previewFence = marker + '~';
  }

  let codeFence = '';
  let inPreview = false;
  return text.split(/\r?\n/).map(line => {
    if (!inPreview) {
      const fence = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
      if (fence) {
        if (!codeFence) codeFence = fence[1];
        else if (fence[1].startsWith(codeFence) && !fence[2].trim()) codeFence = '';
        return line;
      }
      const opening = /^ {0,3}<iframe>(.*)$/i.exec(line);
      if (codeFence || !opening) return line;
      inPreview = true;
      line = previewFence + 'iframe' + (opening[1].trim() ? '\n' + opening[1] : '');
    }
    const closing = /<\/iframe>[ \t]*$/i.exec(line);
    if (!closing) return line;
    inPreview = false;
    const content = line.slice(0, closing.index);
    return (content.trim() ? content + '\n' : '') + previewFence;
  }).join('\n');
}

export function ReplyCodeBlock({ node, children }: PropsWithChildren<ExtraProps>) {
  const { text, state } = useContext(ReplyMarkdownContext);
  const [showSource, setShowSource] = useState(false);
  if (!isValidElement<ComponentProps<'code'>>(children) || children.props.className !== 'language-iframe') {
    return <pre>{children}</pre>;
  }
  if (state === 'streaming') {
    return <div className="flex items-center gap-2 text-[13px] text-zinc-500">
      <span className="size-1.5 animate-pulse rounded-full bg-zinc-500" />正在生成交互预览…
    </div>;
  }

  // Markdown 解析器也会把未闭合的围栏视为代码块，执行前核对原文中的结束标记。
  const block = text.slice(node?.position?.start.offset, node?.position?.end.offset);
  const opening = /^(`{3,}|~{3,})[ \t]*iframe[ \t]*\r?\n/.exec(block)?.[1];
  const closing = /\n {0,3}(`{3,}|~{3,})[ \t]*$/.exec(block)?.[1];
  const html = children.props.children;
  if (state !== 'completed' || !opening || !closing?.startsWith(opening) || typeof html !== 'string' || !html.trim()) {
    return <pre>{children}</pre>;
  }

  return <div className="interactive-preview overflow-hidden rounded-xl border border-zinc-200">
    <div className="flex items-center justify-between border-b border-zinc-200 bg-zinc-50 py-1.5 pr-2 pl-4 text-xs font-medium text-zinc-600">
      <span>{showSource ? 'HTML 源码' : '交互预览'}</span>
      <Button variant="secondary" size="sm" onClick={() => setShowSource(!showSource)}>
        {showSource ? '返回预览' : '查看源码'}
      </Button>
    </div>
    <iframe title="交互预览" sandbox="allow-scripts" referrerPolicy="no-referrer"
      hidden={showSource} srcDoc={previewHead + html} />
    {showSource && <pre>{children}</pre>}
  </div>;
}
