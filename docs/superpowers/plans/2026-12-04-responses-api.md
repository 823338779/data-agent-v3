# runtime-impl Responses API 迁移计划

目标：默认模型接入只使用 `/v1/responses`（OpenRouter 的根地址仍配置为 `https://openrouter.ai/api/v1`）。保留 Spring AI、自有 ReAct 工具循环和浏览器 SSE 契约。不加入协议回退、云端会话依赖或逐条提前执行工具。

1. 将 `ChatApiIntegrationTest` 的协议替身改为只接收 `/v1/responses`。校验历史输入、正文实时送达、函数参数分片、前后正文与工具的顺序、同一 `call_id` 的结果回传、错误脱敏；先确认旧配置无法通过。
2. 在 `ChatConfiguration` 使用现有 Spring AI 依赖中的 `OpenAiResponsesChatModel` 和对应 Options。保留测试用可注入模型、密钥配置、无凭据启动与错误语义；更新 README。
3. 运行 `./mvnw -pl backend/app -am test` 和 `npm test`（在 `frontend` 中），核对变更和残留接口。真实 OpenRouter/OpenAI 调用不纳入本地协议替身验收。
