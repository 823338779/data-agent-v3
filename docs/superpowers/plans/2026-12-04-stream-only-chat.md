# 仅保留流式对话

1. 用 HTTP 测试确认旧 `POST /api/chat` 不再存在，且不会请求模型。
2. 删除同步 Controller、Service、结果 DTO 和 Agent 同步入口；保留 `POST /api/chat/stream`、上游 Responses 流与现有会话/工具语义。
3. 将历史、错误和工具测试迁移到 SSE；替身拒绝非流式模型请求，复验现有浏览器 SSE 契约及前端构建。
