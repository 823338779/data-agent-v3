# Chat API 契约

## HTTP

- `GET /api/config` 返回 `{ configured: boolean, model: string|null, baseUrl: string, maxIterations: number, missing: string[], tools: [{name:string, description:string}] }`，不返回密钥。缺失的变量名为 `AI_API_KEY`、`AI_MODEL`；`AI_BASE_URL` 可选，默认 `https://api.openai.com/v1`。
- `POST /api/chat/stream` 接收 JSON `{ sessionId: string, message: string }`，返回 `text/event-stream`。前端使用 fetch POST，不使用 EventSource GET。原 `POST /api/chat` 已移除。
- `GET /api/conversations` 返回最近 50 个已保存会话：`[{sessionId,title,updatedAt}]`。
- `GET /api/conversations/{sessionId}` 返回 `{id,title,messages}`，消息含已提交的正文和工具结果。未知 ID 返回 404。
- `DELETE /api/conversations/{sessionId}` 清空数据库会话及其历史，返回 204；同一会话已存在活动 Run 时，提交新问题或清空均返回 409。
- sessionId 必填，1–100 字符，只允许字母、数字、下划线、短横线；message 必填非空白，最长 16000 字符。
- 未配置模型返回 503；非法请求返回 400。错误 JSON 为 `{code:string,message:string}`。

## SSE

每条事件使用 `event: TYPE` 与 `data: JSON`，以空行分隔。JSON 结构统一为：

```typescript
type AgentEvent = {
  type: 'STARTED' | 'MODEL_STARTED' | 'TEXT_DELTA' | 'MODEL_COMPLETED'
      | 'TOOL_STARTED' | 'TOOL_COMPLETED' | 'COMPLETED' | 'ERROR';
  sessionId: string;
  iteration: number;
  text: string | null;
  tool: {
    id: string;
    name: string;
    arguments: string;
    result: string | null;
    error: boolean;
    durationMs: number | null;
  } | null;
  status: 'COMPLETED' | 'ITERATION_LIMIT' | 'FAILED' | 'CANCELLED' | null;
};
```

- STARTED 的 iteration 为 0；MODEL_STARTED 表示本轮真实模型请求开始。
- TEXT_DELTA 是模型文本片段；MODEL_COMPLETED 的 text 是本轮完整规范文本，前端以其校正本轮文本。模型推理隐藏内容不作为文本事件发送。
- TOOL_STARTED 给出完整调用 ID、名称和参数；TOOL_COMPLETED 给出真实结果、错误标记和耗时。
- COMPLETED 是终止事件；status 为 COMPLETED 时 text 是最终回答，为 ITERATION_LIMIT 时不伪造答案。
- ERROR 也是终止事件，status 为 FAILED，text 为可展示的错误说明，不含密钥、内部地址或堆栈。
- 未终止就断流时，前端保留已有内容并提示连接中断；主动停止显示已停止。
- 工具名称为 `calculate`（参数 operation 为 ADD/SUBTRACT/MULTIPLY/DIVIDE，left/right 为数值）和 `currentTime`（参数 zoneId，例如 Asia/Shanghai）。

## 前端

本地开发默认监听 5173，`/api` 代理到 `http://127.0.0.1:8080`。只实现已确认的基础功能，不生成演示会话。可通过测试替身验证 UI 和网络协议，但替身不进入生产运行路径。
