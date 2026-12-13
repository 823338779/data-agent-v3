# 飞书知识库直接同步 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 用户粘贴飞书文档链接即可导入，在文档详情手动同步，每天北京时间 03:00 自动检查，仅在内容变化或索引未完成时触发索引。

**Architecture:** 应用凭证由服务端缓存，链接解析到固定的 docx ID。PostgreSQL 在原文档之外保留绑定和读取错误，两个事务依次提交正文和索引状态。手动与定时入口共用服务，检索和预览在融合前批量校验候选文档。

**Tech Stack:** Java 17、Spring Boot 4.2.0、JDK HttpClient、MyBatis-Plus、Flyway、PostgreSQL、elasticsearch-java 8.17.4、JUnit Jupiter、React 19、TypeScript、Vitest。

**Spec:** [飞书文档同步与知识召回冲突处理](../specs/2026-12-13-feishu-knowledge-sync-design.md) · `docs/superpowers/specs/2026-12-13-feishu-knowledge-sync-design.md` · `8cb0b25`。执行前同时阅读设计和计划。 冲突询问由[独立计划](2026-12-13-knowledge-retrieval-conflicts.md)覆盖。

## Global Constraints

- 遵循 `AGENTS.md`。生产和测试用显式 Java 类型，禁止 `var`、匿名类和内部类型，目标类的 Builder 除外。纯数据进入 `model.knowledge`，实体进入 `persistence.entity`。
- 只用应用身份。只读飞书纯文本，不向飞书写入，不接入聊天或个人 OAuth。禁止把应用密钥、凭证、文档正文、分享参数写入日志。
- 账号取登录会话或定时任务从库中取得的所有者。按账号、知识库、文档和有效状态校验后才访问飞书。保留原 Markdown 编辑和重复保存重建索引。
- 健康且未变化的正文不执行数据库新增或更新，不分块、不调用向量服务或 ES。读取失败保留原文和原索引，重试索引不重写正文。
- 直接等待结果，不加队列，不新增 ES 索引。继续使用原有 RAG 开关、向量配置、登录及 CSRF 校验。

## Review Focus

1. 同一篇通过带分享参数的 Wiki 和 docx 链接同时提交，只保留一条绑定和一篇文档。任务 1、4。
2. 飞书成功返回空字符串需要清空旧分块，缺少正文或读取超时必须保留旧知识。任务 1、4。
3. ES 清理只部分成功或上次进程在正文提交后停止，预览与问答都不得暴露残片。任务 3、4。
4. 手动同步撞上定时任务、删除或其他实例，不能覆盖新版本、复活已删文档或泄漏会话锁。任务 2、4、6。
5. 授权恢复后内容没变只清除读取错误。请求返回前切换知识库或关闭弹窗，不能改动新的选择。任务 4、7。

---

## 文件地图与验证命令

根目录下使用 PowerShell。`M/` = `backend/model/src/main/java/com/dataagent/model/knowledge/`，`P/` = `backend/persistence/src/main/java/com/dataagent/persistence/`，`A/` = `backend/app/src/main/java/com/dataagent/app/`，`F/` = `frontend/src/`。`Pt/`、`At/` 把对应路径的 `src/main/java` 换成 `src/test/java`。`{X,Y}.java` 指两个独立文件。`IT` 指 `At/persistence/PersistenceNamingIntegrationTest.java`。

任务 1 交付飞书客户端。任务 2 交付绑定生命周期，任务 3 基于任务 2 做检索过滤。任务 4 组合 1、2、3，任务 5、6 分别开放 HTTP 和调度，任务 7 使用任务 5 的接口。

```powershell
$be = @('-pl','backend/app','-am','-Dsurefire.failIfNoSpecifiedTests=false')
$db = @('-Dnaming.db.tests=true','-Dtest=PersistenceNamingIntegrationTest')
```

- `mvn.cmd @be @db test` 沿用 IT 的随机 schema、`createUser()`、`jdbc` 和 `bean(Class<T>)`。使用专用测试库的 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`。没有运行的集成用例单独报告，连接错误、跳过用例都不算预期失败。
- 每项的两次运行采用同一命令。先确认目标测试因预期行为缺失而失败，完成后检查指定类实际执行且失败、错误、跳过均为 0。每次提交用任务列出的实际路径组成 `$files`，执行 `git add -- $files`、`git diff --cached --check -- $files` 后按路径提交。
- 当前工作区已有 `At/knowledge/RagComponentTest.java` 的修改和 `At/knowledge/StubKnowledgeDocumentPersistenceService.java` 的删除。两处保持原样，不纳入此次提交。使用当前的 `InMemoryKnowledgeDocumentService`。

### Task 1: 应用凭证、链接解析和飞书读取

**Files** 新增 `M/FeishuDocumentRef.java`、`A/knowledge/{FeishuDocumentClient,FeishuReadException}.java`、`At/knowledge/FeishuDocumentClientTest.java`。修改 `backend/app/src/main/resources/application.properties` 和 `.env.example`。

**Interfaces** 消费 `FEISHU_APP_ID`、`FEISHU_APP_SECRET`，映射到 `app.rag.feishu.app-id`、`app.rag.feishu.app-secret`，默认空。客户端提供 `boolean configured()`、`FeishuDocumentRef resolve(String url)`、`String readText(String documentId)`、`String readTitle(String documentId)`。`FeishuDocumentRef(String url, String documentId)` 保留净化后的原链接及 docx ID。`FeishuReadException(String code, String message)` 只含可公开信息。

- [ ] **1.1** 参照 `OpenRouterEmbeddingClientTest` 使用本机 `HttpServer`，为测试构造器传入凭证、两个端点 URI 和 `Clock`。`resolvesSameDocx` 断言 `assertEquals(direct.documentId(), wiki.documentId())`、`assertEquals("https://team.feishu.cn/wiki/w1", wiki.url())`。`rejectsInvalidLinksBeforeCallingFeishu` 对 HTTP、用户信息、异常端口、伪域名、编码路径分隔符及表格路径断言 `assertEquals(0, requestCount.get())`。Wiki 类型为 sheet 时不调正文接口。
- [ ] **1.2** `cachesAndRefreshesAppToken` 断言 `assertEquals("client_credentials", grantType)`、`assertEquals("Bearer first", authorization)`，有效期内只申请一次，到期前重新获取。模拟凭证失效后 `assertEquals(2, tokenCalls.get())`，二次失败停止。`distinguishesMissingFromEmpty` 断言 `assertEquals("", client.readText("empty"))`、`assertThrows(FeishuReadException.class, () -> client.readText("missing"))`。覆盖无权限、超时、限流、服务错误、重定向和非零业务码，均不能返回空文。
- [ ] **1.3** `checksLengthWithoutChangingContent` 断言 `assertEquals(raw, client.readText("limit"))`，用带首尾换行的 200000 字符正文验证原样返回，200001 字符报错。断言 `assertEquals("未命名飞书文档", client.readTitle("untitled"))`，201 字符标题只留 200。执行 `mvn.cmd @be '-Dtest=FeishuDocumentClientTest' test`，预期客户端尚未定义。
- [ ] **1.4** 实现 `resolve`。只接受 HTTPS 的 `feishu.cn` 及其子域，匹配单个 `/docx/{id}` 或 `/wiki/{token}`，移除查询与片段。Wiki 用 `GET /open-apis/wiki/v2/spaces/get_node?token=…`，检查 `data.node.obj_type=docx` 并取 `obj_token`。禁止访问粘贴的网址，生产只用设计指定的凭证地址与 `https://open.feishu.cn`。
- [ ] **1.5** 实现 `configured` 和读取方法。JDK 客户端禁用重定向，连接 5 秒、请求 15 秒。表单 POST 凭证，按 `access_token` 和 `expires_in` 缓存并互斥续取。按[飞书错误码](https://open.feishu.cn/document/server-docs/api-call-guide/generic-error-code)识别应用凭证失效（如 `99991663`）才重取重试一次。用 docx 基本信息的 `data.document.title` 与 `raw_content` 的 `data.content`。标题空用「未命名飞书文档」，最多 200 字符。正文超过 200000 字符报错，不裁剪或 trim。
- [ ] **1.6** 重跑 1.3，检查模拟服务只收到预期的 API 请求，错误不含凭证或原文。用本机模拟地址测试，生产地址固定。客户端、同步服务、事务类和控制器都随 RAG 开关装配，客户端使用 `@Value` 空默认值，让无凭证的知识库正常启动。
- [ ] **1.7** `git commit -m "用飞书应用身份读取授权文档纯文本" -- $files`。

### Task 2: 绑定记录、隔离和原子删除

**Files** 新建 `backend/persistence/src/main/resources/db/migration/V31__knowledge_document_sources.sql`、`P/entity/KnowledgeDocumentSourceEntity.java`、`M/{KnowledgeDocumentSource,KnowledgeSyncTarget}.java`。修改 `P/entity/KnowledgeDocumentEntity.java`、`P/mapper/{KnowledgeBaseMapper,KnowledgeDocumentMapper}.java`、`P/service/{KnowledgeBasePersistenceService,KnowledgeDocumentPersistenceService}.java`、`M/{KnowledgeDocumentSummary,KnowledgeDocumentDetail}.java`、`A/knowledge/KnowledgeBaseService.java`。测试修改 IT、`Pt/service/{KnowledgePersistenceServiceTest,InMemoryKnowledgeStore}.java`、`At/knowledge/{InMemoryKnowledgePersistence,InMemoryKnowledgeBaseService,StubKnowledgeBasePersistenceService,KnowledgeBaseServiceTest}.java`。

**Interfaces** `KnowledgeDocumentSource(String type, String url, String readError)` 是可空的 `source`。`KnowledgeSyncTarget(UUID userId, UUID knowledgeBaseId, UUID documentId)` 限定同步对象。库持久化服务新增 `Optional<KnowledgeBaseEntity> lockOwned(UUID kbId, UUID userId)`。文档持久化服务提供 `void insertSource(KnowledgeDocumentSourceEntity source)`、`Optional<KnowledgeDocumentSourceEntity> lockSource(KnowledgeSyncTarget target, boolean nowait)`、`void updateReadError(KnowledgeSyncTarget target, String error)`、`List<KnowledgeSyncTarget> listSyncTargets()`。

- [ ] **2.1** IT 增加 `bindingIsScopedAndUnique`，同库重复来源 `assertThrows(DuplicateKeyException.class, duplicateInsert)`，另一库可独立绑定。`deletingOwnerRemovesOnlyItsBindings` 验证删除一篇或整个库后 `assertEquals(List.of(otherTarget), documents.listSyncTargets())`，回滚后仍能读取绑定。删除账号后扫描排除该账号。`lockedSourceIsNotResurrected` 用两条独立连接验证 `NOWAIT` 立即失败，删除等待锁释放，删除后重新绑定成功。
- [ ] **2.2** `KnowledgeBaseServiceTest.boundDocumentsAreReadOnly` 验证 `assertEquals("FEISHU", detail.source().type())`、`assertThrows(KnowledgeConflictException.class, editBound)`、`assertNull(manual.source())`。执行 `mvn.cmd @be '-Dtest=KnowledgePersistenceServiceTest,KnowledgeBaseServiceTest,RagComponentTest' test` 和 IT，预期缺少绑定字段或表。
- [ ] **2.3** 迁移按设计建表。`document_id` 为引用文档的 UUID 主键，`knowledge_base_id` 引用知识库，三个非空文本字段 `source_type,external_id,source_url`，可空 `read_error`。唯一键 `(knowledge_base_id,source_type,external_id)`。原表不改。实现锁库、绑定增删、错误回写及有效目标扫描。按归属连接文档、库和账号，锁源时只锁绑定行，分别使用 `FOR UPDATE OF s NOWAIT` 与 `FOR UPDATE OF s`。
- [ ] **2.4** 列表和详情左连接来源，文档实体以 `@TableField(exist=false)` 接收来源类型、链接、读取错误。摘要不查正文。两种 DTO 末尾追加 `KnowledgeDocumentSource source`。`updateDocument` 在保存前拒绝绑定文档，原手写路径不变。
- [ ] **2.5** `KnowledgeBasePersistenceService(KnowledgeBaseMapper mapper, KnowledgeDocumentPersistenceService documents)` 在 `softDelete(UUID id, UUID userId)` 事务中先锁库，再调用 `softDeleteByKnowledgeBase` 并软删库。删除单篇和批量删除均先按归属移除绑定再软删文档。去掉应用层重复软删，PG 事务提交后才清理 ES。同步调整上述测试替身的构造和事务行为。
- [ ] **2.6** 重跑 2.2 两条命令。确认锁冲突、删除后重绑及原手写流程通过。
- [ ] **2.7** `git commit -m "按知识库保存来源并在删除时解除绑定" -- $files`。

### Task 3: 过滤失效分块并识别 ES 部分失败

**Files** 修改 `P/mapper/KnowledgeDocumentMapper.java`、`P/service/KnowledgeDocumentPersistenceService.java`、`A/knowledge/{HybridKnowledgeRetriever,ElasticsearchKnowledgeIndex}.java`、`At/knowledge/{HybridKnowledgeRetrieverTest,KnowledgeRetrievalPreviewTest,InMemoryKnowledgeDocumentService}.java` 和 IT。新增 `At/knowledge/ElasticsearchKnowledgeIndexTest.java`。

**Interfaces** 依赖任务 2 的绑定表。文档持久化服务增加 `Set<UUID> findSearchableDocumentIds(UUID userId, Collection<UUID> kbIds, Collection<UUID> documentIds)`。检索器两个构造器在库服务后接收文档服务。检索和索引对外签名不变。

- [ ] **3.1** 将 `returnsTheHighestRankedElasticsearchHitWithoutDocumentLookup` 改为 `filtersDeletedHitBeforeRanking`，验证 `assertEquals(activeDoc, hits.get(0).documentId())`。IT 测已删除、跨账号、手写及绑定文档的三种索引状态。绑定读取失败且仍为 `INDEXED` 时可见。预览测试中分别提供合法和失效 ID，断言 `assertFalse(report.candidates().stream().anyMatch(c -> c.chunkId().startsWith(deletedDoc + "#")))`。
- [ ] **3.2** `partialDeleteStopsReplacement` 用本机 HTTP 模拟 ES 返回失败项或超时，验证 `assertThrows(IllegalStateException.class, replace)`、`assertEquals(0, bulkRequests.get())`。运行 `mvn.cmd @be '-Dtest=HybridKnowledgeRetrieverTest,KnowledgeRetrievalPreviewTest,ElasticsearchKnowledgeIndexTest' test` 和 IT，预期出现旧分块或继续 bulk。
- [ ] **3.3** 收集 BM25、向量及预览补查的候选 ID，非空时合并为一次限定账号、有效库和文档的查询。仅放行有效手写文档或 `INDEXED` 的有效绑定文档。先过滤再融合，补查只供预览，保留原分数与阈值。检查 ES 清理响应中超时、失败项及版本冲突，清理不完整则抛错，沿用 bulk 错误检查。
- [ ] **3.4** 重跑 3.2 的测试。确认 `assertEquals(1, lookupCount.get())`，空候选不查库，合法低分补查结果仍无 RRF 排名。
- [ ] **3.5** `git commit -m "排除已删除和未完成索引的飞书文档片段" -- $files`。

### Task 4: 首次绑定、直接同步和索引恢复

**Files** 新增 `M/{KnowledgeSyncOutcome,KnowledgeSyncResult}.java`、`A/knowledge/{FeishuKnowledgeService,FeishuSyncTransactions}.java`、`At/knowledge/FeishuKnowledgeServiceTest.java`。修改 `A/knowledge/KnowledgeBaseService.java`、`At/knowledge/{InMemoryKnowledgeDocumentService,InMemoryKnowledgePersistence,RecordingIndexStore}.java` 和 IT。

**Interfaces** 使用任务 1 的客户端和任务 2 的持久化方法。`FeishuKnowledgeService` 提供 `KnowledgeDocumentDetail bind(UUID userId, UUID kbId, String url)`、`KnowledgeSyncResult sync(KnowledgeSyncTarget target)`。`KnowledgeSyncResult(KnowledgeSyncOutcome outcome, KnowledgeDocumentDetail document)`，枚举为 `UPDATED, UNCHANGED, REINDEXED, INDEX_FAILED`。

- [ ] **4.1** `skipsHealthyCopy` 绑定后读取相同文本，验证 `assertEquals(UNCHANGED, result.outcome())`、`assertEquals(before, result.document().updatedAt())`，正文写入、向量、ES 计数增量全为 0。`replacesShorterAndEmptyText` 验证 `assertEquals(original.id(), updated.id())`、`assertEquals(0, empty.chunkCount())`、`assertTrue(index.lastChunks.isEmpty())`。用 IT 对比文档和绑定行的 `xmin`，健康检查无 UPDATE。
- [ ] **4.2** `keepsLastCopyOnReadFailure` 验证读取失败前后正文、哈希和索引时间不变，恢复后 `assertNull(recovered.source().readError())`。`repairsFailedOrPendingCopy` 模拟向量异常、ES 异常和提交正文后中断，验证 `assertEquals(REINDEXED, retried.outcome())` 且没有再次保存正文。`concurrentAliasesCreateOneDocument` 用 IT 并发绑定同一 docx 和 Wiki，断言只有一条内部文档，失败的一方返回冲突。首次读取失败，表中零新增。
- [ ] **4.3** IT 在真实 Spring 事务代理上检查两阶段行为。用独立连接在索引前读取 `PENDING`，两阶段之间删除后断言 `assertEquals(0, index.replacedCount)`。以测试客户端和 `RecordingIndexStore` 提供外部响应，禁止请求生产端点。执行 `mvn.cmd @be '-Dtest=FeishuKnowledgeServiceTest,KnowledgeBaseServiceTest,RagComponentTest' test` 及 IT，预期同步入口未定义。
- [ ] **4.4** 在 `KnowledgeBaseService` 提取共用的 `KnowledgeDocumentEntity newDocument(UUID userId, UUID kbId, String title, String content)`、`void setPendingContent(KnowledgeDocumentEntity doc, String title, String content)`，包内复用 `requireKnowledgeBase`、`requireDocument`、`sha256Hex` 和 `syncDocumentToElasticsearch`。保留 UTF-8 SHA-256、原分块算法和手写文档保存行为。
- [ ] **4.5** `bind` 先校验库归属，再解析来源、读正文和标题。独立 Spring Bean `FeishuSyncTransactions` 的 `@Transactional KnowledgeSyncTarget create(KnowledgeDocumentEntity doc, FeishuDocumentRef ref)` 锁库复核，插入文档和绑定。唯一冲突回滚后再转业务冲突。提交后调用 4.7，首次建立索引失败也返回该文档。
- [ ] **4.6** `sync` 调用 `@Transactional KnowledgeSyncOutcome refresh(KnowledgeSyncTarget target)`。按账号、库、文档检查有效绑定并立即尝试锁定，遇忙返回冲突。在锁内重新读取最新原文，按设计表比对哈希。相同且健康返回 `UNCHANGED`，相同但未完成交给 4.7 修复，变化才取标题并调用 `setPendingContent`。只在有旧错误时清除。飞书读取异常先写 `read_error`，配置 `noRollbackFor = FeishuReadException.class` 让读取错误提交，不得提前覆盖正文。
- [ ] **4.7** `@Transactional KnowledgeDocumentDetail indexCurrent(KnowledgeSyncTarget target)` 在第二个事务等待同一绑定锁，重新读取当前状态，只对仍有效且待建或失败的文档执行索引。已删除则停止，已完成则复用。健康未变跳过此事务。失败返回 `INDEX_FAILED`，成功区分 `UPDATED` 和 `REINDEXED`。两阶段由无外层事务的服务调用，避免同类自调用绕过事务。
- [ ] **4.8** 重跑 4.3，检查读取异常提交、跨事务可见性、索引重试、删除与并发唯一性均通过。
- [ ] **4.9** `git commit -m "按正文哈希直接同步并恢复未完成的文档索引" -- $files`。

### Task 5: 绑定与手动同步 HTTP 接口

**Files** 新增 `M/BindFeishuDocumentRequest.java`、`A/knowledge/FeishuKnowledgeController.java`、`At/knowledge/FeishuKnowledgeControllerTest.java`。修改 `A/knowledge/KnowledgeExceptionHandler.java`。

**Interfaces** 基址 `/api/knowledge-bases/{kbId}/documents`。`POST /feishu` 收 `BindFeishuDocumentRequest(String url)` 返回 201 详情。`POST /{docId}/sync` 无请求体，返回 200 和任务 4 的结果。

- [ ] **5.1** `bindsAndSyncsAsPrincipal` 断言 `assertEquals(HttpStatus.CREATED, response.getStatusCode())`、`assertEquals(UNCHANGED, sync.outcome())`。`deniesForeignOrManualTargetsBeforeReading` 断言越权、跨库、已删除为 404，手写文档或忙碌为 409，`assertEquals(0, feishuRequests.get())`。`upstreamFailureKeepsLogin` 断言 `assertNotEquals(401, status)`。
- [ ] **5.2** 执行 `mvn.cmd @be '-Dtest=FeishuKnowledgeControllerTest,KnowledgeBaseControllerTest,RagComponentTest' test`，预期缺少新接口。
- [ ] **5.3** 控制器从 `@AuthenticationPrincipal AccountPrincipal` 取用户，只接收非空 URL 或路径参数，调用任务 4 服务，沿用 `app.rag.enabled` 条件。登录及 CSRF 规则不放宽。错误沿用 `{code,message}`，链接、类型、长度为 400，源权限不足为 403，源文档不可用或服务异常为 502，缺配置为 503。已有 404/409 沿用原处理器，区分源文档不可访问和本地文档不存在。
- [ ] **5.4** 重跑 5.2，验证已保存但索引失败仍可从 201/200 响应取得文档与失败状态。
- [ ] **5.5** `git commit -m "提供飞书链接绑定和单篇手动同步接口" -- $files`。

### Task 6: 北京时间每日 03:00 逐篇检查

**Files** 新增 `A/config/KnowledgeSchedulingConfiguration.java`、`A/knowledge/FeishuSyncScheduler.java`、`At/knowledge/FeishuSyncSchedulerTest.java`，修改 IT。

**Interfaces** `void FeishuSyncScheduler.syncDaily()` 读取任务 2 的 `listSyncTargets()`，逐个调用任务 4 的 `sync(target)`。通过配置类装配调度器、数据源及服务。

- [ ] **6.1** `firesAtShanghaiThree` 从真实注解取得表达式和时区，验证 `assertEquals("Asia/Shanghai", scheduled.zone())`、`assertEquals(shanghaiMidnight.plusHours(3), cron.next(shanghaiMidnight))`，03:00 后下一次为次日 03:00。`continuesAfterOneFailure` 让第一篇失败、第二篇遇忙，断言第三篇仍已检查。未配置时 `assertEquals(0, scans.get())`。IT 让手动同步持有一条绑定锁，定时任务只检查其余文档，释放后验证同篇只有一次索引调用。
- [ ] **6.2** IT 的 `onlyOneBatchAndReleasesLockAfterFailure` 用两条连接并发触发，验证 `assertEquals(1, batchCount.get())`，失败后另一连接 `assertTrue(lockAcquired)`。执行 `mvn.cmd @be '-Dtest=FeishuSyncSchedulerTest,RagComponentTest' test` 与 IT，预期尚无调度器。
- [ ] **6.3** 配置类沿用 RAG 开关和 `@EnableScheduling`。`@Scheduled(cron="0 0 3 * * *", zone="Asia/Shanghai")` 方法先检查 `configured()`。独立 JDBC 连接执行 `pg_try_advisory_lock(742013, 3)`，未取得即返回，持锁者在 `finally` 中用同一连接解锁再归还。逐条处理，不设批次事务。单篇失败记录内部 ID 和错误类别，批次统计成功、无变更、跳过和失败。
- [ ] **6.4** 重跑 6.2。验证 RAG 禁用时没有调度器，配置缺失不影响手写文档，单篇失败后锁仍释放。
- [ ] **6.5** `git commit -m "每天北京时间三点同步有效的飞书文档" -- $files`。

### Task 7: 管理页绑定与同步

**Files** 修改 `F/{api.ts,KnowledgeBaseManager.tsx,KnowledgeBaseManager.test.tsx,styles.css}`。

**Interfaces** 消费任务 5。`KnowledgeDocumentSummary` 增加 `source: {type:'FEISHU',url:string,readError:string|null}|null`。导出 `bindFeishuDocument(kbId: string, url: string, signal?: AbortSignal): Promise<KnowledgeDocumentDetail>` 和 `syncKnowledgeDocument(kbId: string, docId: string, signal?: AbortSignal): Promise<KnowledgeSyncResult>`，后者包含四种 `outcome` 和 `document`。

- [ ] **7.1** `bindsFeishuAsReadOnly` 断言 `expect(api.bindFeishuDocument).toHaveBeenCalledWith('kb-1', url, expect.any(AbortSignal))`、`expect(screen.queryByLabelText('Markdown 正文')).toBeNull()`。校验成功数量只加一、失败保留输入、原文链接、空白换行、最近成功索引与无索引状态。
- [ ] **7.2** `syncsOnlyOnceAndKeepsSelection` 使用延迟响应，双击后 `expect(api.syncKnowledgeDocument).toHaveBeenCalledTimes(1)`，切库或关闭后旧响应不得修改新选择。四种结果逐项核对设计中的提示。读取失败时旧正文仍在，恢复且未变化时清除旧错误。执行 `npm.cmd --prefix frontend test -- --run src/KnowledgeBaseManager.test.tsx`，预期找不到绑定入口。
- [ ] **7.3** 在 `api.ts` 使用 `apiJson` 和路径编码，首次发送 `{url}`，同步仅发 POST。绑定表单提示应用权限范围、内部副本保留和向量服务数据去向。保留 Markdown 操作，飞书文档只读、以文本渲染，提供「打开飞书原文」「立即同步」「删除文档」。同步中禁用重复操作，按当前库、文档及请求生命周期应用返回结果。
- [ ] **7.4** 重跑 7.2。执行 `npm.cmd --prefix frontend test -- --run` 和 `npm.cmd --prefix frontend run build`，要求零失败且 TypeScript、Vite 均成功。在本地模拟响应下核对窄屏和宽屏可粘贴链接、查看状态、重试和删除。
- [ ] **7.5** 执行 `mvn.cmd -pl backend/app -am test` 和 IT，检查 `BUILD SUCCESS` 与目标套件实际执行。用非生产样例文档核对首次导入、无变化、变短及撤权四种情况，对照 PG 原文、ES 检索和预览。实际服务未配置时分别报告模拟结果和未完成的联调。
- [ ] **7.6** `git commit -m "在知识库管理页绑定并直接同步飞书文档" -- $files`。
