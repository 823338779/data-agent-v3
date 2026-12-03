# 基于 MemoryStore 的跨会话记忆设计

> 最新存储调整（2026-12-04）：按用户后续要求，Store 实现改为框架 `DatabaseStore`，使用现有 PostgreSQL 配置和默认 `spring_ai_store` 表。重启后记忆保留。独立 JDBC 连接保持记忆工具即时提交的语义，`RunnableConfig.store(...)` 及示例的两个工具接口不变；不使用旧 `chat_memory` 表。下文有关 MemoryStore 和重启清空的内容为先前方案记录，以本段为准。

> 执行调整（2026-12-04）：用户在实施中要求“按示例代码实现”，并将工具改为官方示例的两个独立类。最终采用 `saveMemory(namespace,key,value)` 和 `getMemory(namespace,key)`，不再实施下文原提案中的分页、独立删除工具及后端固定命名空间。个人偏好由提示和技能约定放在 `users/local-user/memories` 命名空间、`preferences` key 的 `value.rules` 中；遗忘通过读取、移除规则并保存完整 value 实现。共享 MemoryStore、重启清空、保留聊天历史及不使用旧表的目标不变。另按用户后续要求在应用模块引入 Lombok。以下正文保留为原批准设计记录，冲突处以本段和当前实现为准。

日期：2026-12-04

状态：待用户审阅；本文件只记录设计，不表示实现已经获得批准。

规模：在现有聊天链路中增加共享 Store 和记忆工具的小范围变更。

## 目标与已确认选择

同一用户在会话 A 中保存的记忆，可以在会话 B 中通过工具读取，同时保持各会话对话历史独立。

用户已确认：

- 使用 Spring AI Alibaba 的 Store 机制，参考官方 `MemoryExample.example5_crossSessionMemory()`。
- 存储实现选择框架 `MemoryStore`，由所有会话共享一个实例。
- 不再使用现有 `chat_memory` 表和 `MemoryMapper` 作为记忆存取入口。
- 当前先产出设计文档。

“跨会话”限于同一后端进程的存活期间。进程重启后 Store 为空；已有 PostgreSQL 会话、可见轮次和检查点仍按原有机制恢复。

## 现状与约束

项目为单用户、多会话聊天应用。`ChatService` 每轮调用 `AgentRuntime`，后者创建 ReactAgent，并使用会话 UUID 作为 `threadId`。目前 `RunnableConfig` 尚未配置 Store。

当前工作区的 Agent Framework 依赖为 `2.1.0.1`，参考示例来自 `v1.1.2.2`。接入沿用示例的机制，API 以项目实际依赖为准，不调整版本。

系统提示和 `session-summarize`、`memory-organization` 技能已经引用一个尚未实现的 `memory` 工具，并约定只有用户明确要求保存、更正或遗忘时才修改偏好。新工具接入时需同步这些引用，避免技能调用不存在的工具。

## 方案比较（Approaches）

| 方案 | 取舍 | 决定 |
| --- | --- | --- |
| 框架 MemoryStore | 无新增外部依赖；进程内共享；重启清空 | 用户选择 |
| 框架 DatabaseStore + PostgreSQL | 可在重启后保留；需要独立 Store 表与数据库初始化 | 本次不采用 |

旧 `chat_memory` 不作为新方案的数据源，也不迁移其内容。此次不执行数据库 DROP 或删除现有数据；旧表和 Mapper 的物理清理由后续明确的清理任务处理。

## 接入设计

### Store 生命周期与调用链

在 `AgentConfiguration` 注册一个 Spring 单例 `MemoryStore` Bean，消费者依赖框架 `Store` 接口。通过 `ChatService` 将同一实例传给 `AgentRuntime`，每轮配置：

- `threadId`：当前会话 UUID，继续用于检查点隔离。
- `user_id`：后端固定的单用户标识 `local-user`。
- `store`：上述共享 Store 实例。

工具按示例从 `ToolContext` 的 `AGENT_CONFIG_CONTEXT_KEY` 取得当前 `RunnableConfig`，再通过 `config.store()` 存取记忆。不得在每轮、每个 Agent 或每次工具调用中创建新 MemoryStore。

### 记忆结构与用户范围

以下为本设计提出的默认选择，尚待用户随文档确认：

- 命名空间固定为 `["users", "local-user", "memories"]`，由后端根据调用配置构造，不使用会话 ID。
- 每条记忆具有独立、稳定的 `key`，`value` 为 JSON 对象，使用框架 `StoreItem` 表示。例如 key 为 `reply-style`，value 为 `{"text":"回答优先使用简洁中文"}`。
- 继续沿用已有技能的内容边界：首版主要保存用户明确指定的跨会话偏好和默认设置。临时任务、业务口径和工具返回内容不自动转成个人偏好。
- `user_id` 元数据用于构造命名空间，本身不会自动提供用户隔离；本次不增加登录或多用户功能。

### 工具接口

保存和读取沿用官方示例的工具拆分。为衔接现有“查看全部偏好”和“遗忘”约定，提出以下最小扩展：

| 工具 | 输入 | 行为 |
| --- | --- | --- |
| `saveMemory` | `key`、`value` | 使用 `putItem` 保存；相同 key 整条替换，不隐式合并 JSON 字段 |
| `getMemory` | 可选 `key`、可选 `offset` | 有 key 时调用 `getItem`；无 key 时通过 `searchItems` 按固定命名空间列出记忆，每页 20 条，并返回 `nextOffset` |
| `deleteMemory` | `key` | 使用 `deleteItem` 删除用户明确指定的条目；不存在时返回“未找到” |

命名空间不向模型开放任意输入。工具返回实际 key、value 和操作结果；读取缺失不编造内容。修改已有记忆或遗忘前，先读取当前条目确定目标。以新 `StoreItem` 写入，避免原地修改 `getItem` 返回对象中的可变 Map。

上述枚举和删除是本设计补充，不属于示例 5 的原始两个工具。枚举解决新会话不知道已存 key 的问题；删除衔接项目现有遗忘约定。不增加独立搜索工具、向量索引、批处理或清空全部的工具。

### 召回与技能衔接

采用示例 5 的工具驱动方式。系统提示引导模型在问题涉及已存偏好、用户询问记忆或需要更正记忆时先读取 Store；保存和删除只在用户明确提出相应要求后执行。此规则由提示和技能指导，不宣称工具具有自然语言授权判定能力。

更新系统提示与相关技能，将旧的 `memory` 调用替换为新工具，并在汇总、整理偏好时分页读取所有相关条目。候选清单和整理建议本身不触发写入。

首版不增加自动学习 Hook，不在每次请求中全量注入所有记忆。历史摘要、检查点和旧工具回执不作为当前 Store 的权威快照；需要确认现有记忆时重新调用 `getMemory`。重启后工具返回空结果，即使旧聊天历史中仍能看到过去的记忆回执。

## 一致性与失败行为

MemoryStore 的单次操作使用框架提供的线程安全机制。不同会话同时写入不同 key 互不覆盖；写入相同 key 时以最后一次完成的 `putItem` 为准。本次不添加版本冲突检测或跨工具事务。

Store 写入在工具执行时立即生效，不受 `ChatService.send` 的数据库事务控制。若工具写入成功后模型请求失败，记忆仍保留，可见聊天轮次可能回滚。恢复或重试可能再次执行工具；用稳定 key 保存相同值不会新增重复条目，重复删除返回未找到。

已提交请求继续沿用现有请求幂等逻辑，不再次运行 Agent。同步接口和 SSE 接口共用同一条 Store 接入链路，工具记录沿用现有展示和持久化方式。

## 变更范围与非目标

预计修改 `AgentConfiguration`、`ChatService`、`AgentRuntime`，增加记忆工具，并调整直接相关的技能、README 和测试。保留当前工作区已有修改。

不新增前端管理页面、HTTP 记忆管理接口、数据库持久化、旧记忆迁移、自动偏好提取、RAG 或向量检索。不同进程或不同部署实例之间不共享记忆。

## 验收标准

1. 会话 A 通过工具保存偏好，会话 B 读取到同一 key 和 value；A、B 的普通对话历史仍各自独立。
2. 同一 key 更新后，新会话读到新值；不同 key 的记忆同时保留。
3. 无 key 的读取可分页列出全部条目，包括超过 20 条的情况；删除后在其他会话读取为未找到。
4. 普通聊天和只生成候选、整理建议时不写入 Store。
5. 后端重启后，原有会话与聊天记录可恢复，Store 查询为空；不从旧表或检查点自动恢复 Store。
6. 记忆工具成功后再模拟模型失败，可验证工具效果仍存在；已提交请求重试不重复执行工具。
7. 同步与流式调用均可访问 Store，工具结果继续经过现有工具记录链路。
8. 用模型协议替身验证实际工具调用和第二个会话读取的值，并执行受影响的现有回归检查；不依赖真实模型回答的随机性判断功能是否成立。

## 实现时可自行决定的细节

工具类组织、错误回执字段和测试 fixture 沿用项目现有风格。上述工具补充、固定单用户命名空间、显式写入及按需召回属于本设计的提案；文档获批后再编写实施计划。

## 参考

- [官方 MemoryExample.java，v1.1.2.2](https://github.com/alibaba/spring-ai-alibaba/blob/v1.1.2.2/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/MemoryExample.java)
- [官方记忆管理文档](https://www.java2ai.com/en/docs/1.x/frameworks/agent-framework/advanced/memory/)
- 当前本机 Maven 依赖中的 `2.1.0.1` 源码：`Store`、`MemoryStore`、`StoreItem`、`StoreSearchRequest`。
