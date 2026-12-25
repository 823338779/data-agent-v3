import { afterEach, expect, it } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { AssistantReply } from './App';
import type { AssistantMessage } from './types';

const html = '<button onclick="this.textContent++">0</button>';
const block = '```iframe\n' + html + '\n```';
const tagged = '<iframe>\n' + html + '\n</iframe>';

function reply(text: string, state: AssistantMessage['state'] = 'completed') {
  return <AssistantReply message={{
    id: 'a', role: 'assistant', state, phase: 'model', note: null,
    parts: [{ kind: 'text', text, iteration: 1 }],
  }} />;
}

afterEach(cleanup);

it('renders iframe fences in a mixed Markdown reply and isolates the HTML', () => {
  const { container } = render(reply([
    '说明', block, '```html\n' + html + '\n```', '`iframe`', '<iframe src="https://example.com"></iframe>',
    '```iframe\n<p>第二个预览</p>\n```', '**结束**',
  ].join('\n\n')));
  const frames = container.querySelectorAll('iframe');
  expect(frames).toHaveLength(2);
  expect(frames[0].title).toBe('交互预览');
  expect(frames[0].getAttribute('sandbox')).toBe('allow-scripts');
  expect(frames[0].getAttribute('referrerpolicy')).toBe('no-referrer');
  expect(frames[0].hasAttribute('src')).toBe(false);
  const doc = frames[0].getAttribute('srcdoc')!;
  expect(doc).toContain(html);
  expect(doc.slice(0, doc.indexOf(html))).toContain("default-src 'none'");
  expect(doc).toContain("script-src 'unsafe-inline'");
  expect(frames[1].getAttribute('srcdoc')).toContain('<p>第二个预览</p>');
  expect(container.querySelector('.markdown button[onclick]')).toBeNull();
  expect(container.querySelector('pre > code.language-html')?.textContent?.trim()).toBe(html);
  expect(container.querySelector('strong')?.textContent).toBe('结束');
});

it('allows only the pinned Tailwind browser script as an external preview resource', () => {
  const tailwindUrl = 'https://cdn.jsdelivr.net/npm/@tailwindcss/browser@4.1.18/dist/index.global.js';
  const content = `<script src="${tailwindUrl}"></script><p class="text-lg">预览</p>`;
  render(reply('```iframe\n' + content + '\n```'));
  const frame = screen.getByTitle('交互预览');
  const doc = new DOMParser().parseFromString(frame.getAttribute('srcdoc')!, 'text/html');
  const policy = doc.querySelector('meta[http-equiv="Content-Security-Policy"]')!.getAttribute('content')!;
  const directives = Object.fromEntries(policy.split(';').map(value => value.trim().split(/\s+/))
    .map(([name, ...sources]) => [name, sources]));
  expect(directives['script-src']).toEqual(["'unsafe-inline'", tailwindUrl]);
  expect(directives['default-src']).toEqual(["'none'"]);
  expect(directives['style-src']).toEqual(["'unsafe-inline'"]);
  expect(directives['img-src']).toEqual(['data:']);
  expect(directives['base-uri']).toEqual(["'none'"]);
  expect(directives['form-action']).toEqual(["'none'"]);
  expect(directives['connect-src'] ?? directives['default-src']).toEqual(["'none'"]);
  expect(frame.getAttribute('sandbox')).toBe('allow-scripts');
  expect(frame.getAttribute('referrerpolicy')).toBe('no-referrer');
});

it('renders a standalone iframe wrapper alongside Markdown and fenced previews', () => {
  const content = '<style>svg{width:100%}</style>\r\n\r\n<svg></svg>\r\n<script>const label = "```";</script>';
  const { container } = render(reply(['拓扑图', '<iframe>', content, '</iframe>', '**读图说明**', block].join('\r\n')));
  const frames = screen.getAllByTitle('交互预览');
  expect(frames).toHaveLength(2);
  expect(frames[0].getAttribute('sandbox')).toBe('allow-scripts');
  const doc = frames[0].getAttribute('srcdoc')!;
  expect(doc.replaceAll('\r\n', '\n')).toContain(content.replaceAll('\r\n', '\n'));
  expect(doc).not.toContain('<iframe>');
  expect(frames[1].getAttribute('srcdoc')).toContain(html);
  expect(container.querySelector('.markdown svg, .markdown script')).toBeNull();
  expect(container.querySelector('strong')?.textContent).toBe('读图说明');
});

it('keeps fence markers inside the preview and separates adjacent iframe wrappers', () => {
  const content = '<pre>\n~~~\n```\n</pre>';
  render(reply('<iframe>\n' + content + '\n</iframe>\n<iframe>' + html + '</iframe>'));
  const frames = screen.getAllByTitle('交互预览');
  expect(frames).toHaveLength(2);
  expect(frames[0].getAttribute('srcdoc')).toContain(content);
  expect(frames[1].getAttribute('srcdoc')).toContain(html);
});

it('leaves iframe examples, attributed tags and incomplete wrappers inert', () => {
  const { container } = render(reply([
    '```html\n' + tagged + '\n```', '~~~text\n' + tagged + '\n~~~',
    '例如 `<iframe>示例</iframe>`', '<iframe src="https://example.com">\n' + html + '\n</iframe>',
    '<iframe srcdoc="test">\n' + html + '\n</iframe>', '<iframe>\n\n</iframe>', '<iframe>\n' + html,
  ].join('\n\n')));
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.querySelector('code.language-html')?.textContent?.trim()).toBe(tagged);
  expect(container.querySelector('code.language-text')?.textContent?.trim()).toBe(tagged);
});

it.each([block, tagged])('waits for the final response and keeps the frame when viewing source (%#)', text => {
  const { container, rerender } = render(reply(text.slice(0, -3), 'streaming'));
  expect(container.querySelector('iframe')).toBeNull();
  expect(screen.getByText('正在生成交互预览…')).toBeTruthy();
  rerender(reply(text, 'streaming'));
  expect(container.querySelector('iframe')).toBeNull();
  rerender(reply(text));
  const frame = screen.getByTitle('交互预览');
  fireEvent.click(screen.getByRole('button', { name: '查看源码' }));
  expect(frame.hidden).toBe(true);
  expect(screen.getByText(html).tagName).toBe('CODE');
  fireEvent.click(screen.getByRole('button', { name: '返回预览' }));
  expect(screen.getByTitle('交互预览')).toBe(frame);
  expect(frame.hidden).toBe(false);
});

it('accepts a longer closing fence and Windows line endings', () => {
  render(reply('~~~iframe\r\n' + html + '\r\n~~~~'));
  expect(screen.getByTitle('交互预览').getAttribute('srcdoc')).toContain(html);
});

it.each([
  block.slice(0, -3), '````iframe\n' + html + '\n```', '```iframe\n\n```', '```iframe-demo\n' + html + '\n```',
  '```iframe\n' + html + '\n~~~', '```iframe\n' + html + '\n    ```',
])('keeps incomplete, empty and unrelated fences as code: %s', text => {
  const { container } = render(reply(text));
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.querySelector('pre > code')).not.toBeNull();
});

it.each(['stopped', 'failed', 'limit'] as const)('leaves %s replies inert', state => {
  const { container } = render(reply(block + '\n\n' + tagged, state));
  expect(container.querySelector('iframe')).toBeNull();
  expect(screen.getAllByText(html, { selector: 'code' })).toHaveLength(2);
});
