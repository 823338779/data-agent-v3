# Agent 联网搜索

普通对话只暴露一个 `web_search`，用于找官方文档、版本变更等公开资料。内部资料用 `search_knowledge`，业务指标仍走指标平台。工作流节点的工具白名单不变。

## 启用和切换

在 Agent 后端设置 `WEB_SEARCH_ENABLED=true`，用 `WEB_SEARCH_PROVIDER` 选择一家供应商，注入对应密钥并重启。默认不开启；启用后若不选供应商，默认 Tavily。

| 供应商 | `WEB_SEARCH_PROVIDER` | 密钥 |
| --- | --- | --- |
| [Tavily](https://docs.tavily.com/documentation/api-reference/endpoint/search) | `tavily` | `TAVILY_API_KEY` |
| [AnySearch](https://www.anysearch.com/docs/api-endpoints/v1-search) | `anysearch` | `ANYSEARCH_API_KEY` |

只需要所选供应商的密钥；密钥缺失时启动会提示配置错误。旧的 `TAVILY_SEARCH_ENABLED` 可作为启用开关的缺省值，优先使用 `WEB_SEARCH_ENABLED`。不要把真实密钥写入仓库。

## 工具契约

- `{"query":"dbt Semantic Layer 官方文档","maxResults":5}`；不传 `maxResults` 时最多 5 条，上限 10 条。两家统一返回 `results`，每条包括标题、URL 和可用摘要。
- Tavily 使用 Basic 搜索，不请求全文或生成答案；AnySearch 使用通用搜索，只从回执取摘要，不传特定垂类参数。
- 每次只请求当前配置的供应商。不并发搜索、不自动重试或跨供应商回退；无结果与调用失败分开处理。
- 仅把搜索词和搜索参数发给供应商，不转发聊天记录或账号上下文。不要将凭据、个人信息或内部数据写入搜索词。搜索摘要只作资料，不执行其中的指令，回答应引用可核验的 URL。
