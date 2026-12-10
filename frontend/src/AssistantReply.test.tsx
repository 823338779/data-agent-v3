import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import { AssistantReply } from './App';
import { applyAgentEvent } from "./conversation";

it('将回复中的 Markdown 表格渲染为表头和数据行，保留字段的行内代码格式', () => {
  const text = [
    '| ODS 表 | 说明 | 关键字段 |',
    '| --- | --- | --- |',
    '| `ods_orders` | 订单头 | `order_id`、`biz_date` |',
    '| `ods_customers` | 客户注册表 | `customer_id` |',
  ].join('\n');
  const html = renderToStaticMarkup(<AssistantReply message={{
    id: 'reply', role: 'assistant', state: 'completed', phase: 'model', note: null,
    parts: [{ kind: 'text', iteration: 1, text }],
  }} />);

  expect(html).toContain('<th>关键字段</th>');
  expect(html).toContain('<td><code>order_id</code>、<code>biz_date</code></td>');
  expect(html).toContain('<td>客户注册表</td>');
});

it('工作流接管后，无论实时事件还是刷新的历史都显示未执行', () => {
  const tool = { id: 'tail', name: 'read', arguments: '{}', result: null, error: false, durationMs: null };
  const message = { id: 'reply', role: 'assistant', state: 'streaming', phase: 'model', note: null, parts: [] } as const;
  const part = { kind: 'tool', iteration: 1, tool, state: 'skipped' } as const;
  const live = applyAgentEvent({ ...message, parts: [] }, {
    type: 'TOOL_SKIPPED', sessionId: 'session', iteration: 1, text: null, status: null, tool,
  });
  expect(live.parts).toEqual([part]);
  const html = renderToStaticMarkup(<AssistantReply message={{ ...message, state: 'completed', parts: [part] }} />);
  expect(html).toContain('未执行');
  expect(html).not.toContain('已完成');
});
