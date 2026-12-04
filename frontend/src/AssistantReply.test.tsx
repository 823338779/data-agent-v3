import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import { AssistantReply } from './App';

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
