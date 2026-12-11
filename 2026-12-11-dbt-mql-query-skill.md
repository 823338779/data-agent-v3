# `dbt-mql-query` Skill 与 `references/` 按需加载实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将现有 `dbt-metric-query` 升级改名为 `dbt-mql-query`（精炼四步主干 `SKILL.md` + 4 份 `references/` 参考文档，同时覆盖用户取数与 LLM 自主分析生成意图），并扩展后端 `read_skill` 支持按白名单按需读取 Skill 的 `references/` 文档。

**Architecture:** 在 `FileSystemSkillRegistry` 启动扫描阶段为每个 Skill 建立 `references/` 单层普通文件白名单 `Map<String, Map<String, Path>>`，向 `ReadSkillTool` 暴露可选参数 `reference` 并同步更新 `SkillCatalogInterceptor` 提示词；随后将原 `skills/dbt-metric-query` 迁移重构为 `skills/dbt-mql-query/` 与 4 份职责单一的参考文档，并更新其余 4 个 Skill 的交叉引用。

**Tech Stack:** Java (Spring Boot 4.2 / Spring AI), Maven (`backend/tool`, `backend/runtime`), JUnit 5, Markdown Skills (`./skills/`).

**Spec:** `2026-12-11-dbt-mql-query-skill-design.md`

## Global Constraints

- 遵守 `AGENTS.md`：禁止防御性编程；直白清楚表达业务目的和逻辑；Java 代码禁止使用 `var` 声明变量。
- 不改变现有 `query_metrics` / `query_sql` 后端工具及 JSON Schema 协议，不新增通用本地文件读取工具。
- `FileSystemSkillRegistry` 仅按启动时登记的白名单 Map 查找 `reference`，绝不用模型输入直接拼接文件系统路径。
- `read_skill` 的 `reference` 必须为可选参数；不传或空白时保持原行为，返回 `SKILL.md` 去除 front matter 后的正文。
- 严禁在权限 403 或维度未核实时引导模型绕过 MQL 去调用 `query_sql`。

## Review Focus

1. `reference` 为空白字符串（`""` / `"   "`）时，应等同未传 `reference` 返回 `SKILL.md` 正文，而不是报“未找到参考文档” — 固定于 Task 1 `FileSystemSkillRegistryTest`。
2. `reference` 传入路径穿越值（如 `"../SKILL.md"`、`"/etc/passwd"`）时，必须被白名单直接拒绝并抛 `IllegalArgumentException`，不得访问 `references/` 之外文件 — 固定于 Task 1 `FileSystemSkillRegistryTest`。
3. `references/` 下包含嵌套子目录时，启动扫描只登记直属普通文件并忽略子目录，不抛异常 — 固定于 Task 1 `FileSystemSkillRegistryTest`。
4. Skill 未建 `references/` 目录时，传入任意非空 `reference` 应抛出包含“没有可用参考文档”的清晰错误 — 固定于 Task 1 `FileSystemSkillRegistryTest`。
5. 真实仓库 `./skills` 目录中 `dbt-mql-query` 与全部 4 份 `references/*.md` 均可被 `FileSystemSkillRegistry` 正常加载，且仓库内无残留的 `dbt-metric-query` 引用 — 固定于 Task 3 与 Task 4 验收步骤。

---

## File Structure

- Modify: `backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java` — 扫描各 Skill 的 `references/` 白名单，新增 `readSkill(String name, String reference)`。
- Create: `backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java` — 覆盖 `FileSystemSkillRegistry` 与 `ReadSkillTool` 的参考文档读取及全部 Review Focus 场景。
- Modify: `backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java` — 给 `ReadSkillArguments` 增加可选参数 `reference` 并透传给 `FileSystemSkillRegistry`。
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillCatalogInterceptor.java` — 更新系统提示词，说明可通过 `read_skill(skill_name, reference)` 按需读取技能正文指引的参考文档。
- Modify: `backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java` — 更新 `read_skill` 的 Schema 契约断言（属性 `skill_name` + `reference`，必填 `skill_name`）。
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/extension/ExtensionLayerTest.java` — 验证 `SkillCatalogInterceptor` 提示词包含 `reference` 按需读取指引。
- Create: `skills/dbt-mql-query/SKILL.md` — 四步 MQL 主干流程与参考文档索引。
- Create: `skills/dbt-mql-query/references/dbt-asset-derivation.md` — dbt 资产解析、新版/旧版 YAML 溯源、实体路径与时间粒度推导。
- Create: `skills/dbt-mql-query/references/intent-to-mql.md` — 查询意图（含 LLM 自主分析生成意图）到 `query_metrics` 参数协议的映射与回执解读规范。
- Create: `skills/dbt-mql-query/references/mql-examples.md` — 典型取数与 LLM 自主分析组合查询的 MQL 示例。
- Create: `skills/dbt-mql-query/references/dataset-sql-fallback.md` — MQL 无法表达时的只读 `query_sql` 兜底流程。
- Delete: `skills/dbt-metric-query/SKILL.md` — 移除旧名称 Skill 目录。
- Modify: `skills/dbt-asset-discovery/SKILL.md`、`skills/dbt-metric-analysis/SKILL.md`、`skills/dbt-model-development/SKILL.md`、`skills/metricflow-metric-development/SKILL.md` — 同步更新 `dbt-metric-query` → `dbt-mql-query`。

---

### Task 1: 扩展 `FileSystemSkillRegistry` 支持 `references/` 白名单扫描与按需读取

**Files:**
- Modify: `backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java`
- Test: `backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java`

**Interfaces:**
- Consumes: `SkillMetadata(String name, String description, Path skillPath)`
- Produces:
  - `FileSystemSkillRegistry.readSkill(String name)` → 保持兼容，委托 `readSkill(name, null)`
  - `FileSystemSkillRegistry.readSkill(String name, String reference)` → 返回 `SKILL.md` 去除 front matter 后的正文（`reference` 为 `null` 或 blank）或白名单内 `references/<reference>` 的完整 UTF-8 文本

- [ ] **Step 1: 编写失败单测 `FileSystemSkillRegistryTest`**

创建 `backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java`，覆盖以下 4 个测试方法（不使用 `var`）：

```java
package com.dataagent.tool.skills;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FileSystemSkillRegistryTest {
    @TempDir Path tempDir;

    @Test
    void readsSkillBodyWhenReferenceIsNullOrBlank() throws IOException {
        writeSkill("demo-skill", "Demo body", "guide.md", "Guide text");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertEquals("Demo body", registry.readSkill("demo-skill").strip());
        assertEquals("Demo body", registry.readSkill("demo-skill", null).strip());
        assertEquals("Demo body", registry.readSkill("demo-skill", "   ").strip());
    }

    @Test
    void readsRegisteredReferenceFileAndIgnoresSubdirectories() throws IOException {
        Path skillDir = writeSkill("demo-skill", "Demo body", "intent-to-mql.md", "MQL rules");
        Files.createDirectories(skillDir.resolve("references/nested"));
        Files.writeString(skillDir.resolve("references/nested/ignored.md"), "ignored");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertEquals("MQL rules", registry.readSkill("demo-skill", "intent-to-mql.md"));
        IllegalArgumentException nestedFailure = assertThrows(IllegalArgumentException.class,
                () -> registry.readSkill("demo-skill", "nested/ignored.md"));
        assertTrue(nestedFailure.getMessage().contains("intent-to-mql.md"));
    }

    @Test
    void rejectsPathTraversalReferenceName() throws IOException {
        writeSkill("demo-skill", "Demo body", "guide.md", "Guide text");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertThrows(IllegalArgumentException.class, () -> registry.readSkill("demo-skill", "../SKILL.md"));
        assertThrows(IllegalArgumentException.class, () -> registry.readSkill("demo-skill", "/etc/passwd"));
    }

    @Test
    void reportsClearErrorWhenSkillHasNoReferencesDirectory() throws IOException {
        Path skillDir = tempDir.resolve("plain-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: plain-skill\ndescription: Plain\n---\nBody\n");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> registry.readSkill("plain-skill", "guide.md"));
        assertTrue(failure.getMessage().contains("没有可用参考文档"));
    }

    private Path writeSkill(String name, String body, String refName, String refBody) throws IOException {
        Path skillDir = tempDir.resolve(name);
        Files.createDirectories(skillDir.resolve("references"));
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: Test\n---\n" + body + "\n");
        Files.writeString(skillDir.resolve("references").resolve(refName), refBody);
        return skillDir;
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f backend/pom.xml -pl tool -Dtest=FileSystemSkillRegistryTest test`
Expected: FAIL（编译失败，`readSkill(String, String)` 尚未定义）

- [ ] **Step 3: 在 `FileSystemSkillRegistry.java` 中实现 `references/` 扫描与 `readSkill(String name, String reference)`**

- 新增字段 `private final Map<String, Map<String, Path>> referencesBySkill;`
- 在构造器扫描每个 `skillFile` 时，检查同级 `references` 目录（`Files.isDirectory(referencesDir)`），仅收集直属普通文件（`Files.isRegularFile`），按文件名存入 `TreeMap<String, Path>` 并不可变包装；无 `references` 目录时登记 `Map.of()`。
- 保留 `public String readSkill(String name) throws IOException`，内部调用 `return readSkill(name, null);`。
- 实现 `public String readSkill(String name, String reference) throws IOException`：
  - 校验 `name` 非空且在 `skillsByName` 中存在；
  - 若 `reference == null || reference.isBlank()`，返回去除 front matter 的 `SKILL.md` 正文；
  - 否则用 `reference.strip()` 在 `referencesBySkill.get(name)` 中查找：
    - 若该 Skill 的参考文档 Map 为空，抛 `IllegalArgumentException("技能 " + name + " 没有可用参考文档")`;
    - 若未命中，抛 `IllegalArgumentException("技能 " + name + " 未找到参考文档：" + key + "，可用参考文档：" + String.join(", ", available.keySet()))`;
    - 命中则返回 `readText(referencePath)`。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f backend/pom.xml -pl tool -Dtest=FileSystemSkillRegistryTest test`
Expected: PASS（4 tests pass）

- [ ] **Step 5: 提交 Task 1**

```bash
git add backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java
git commit -m "feat(skills): support allowlisted references lookup in FileSystemSkillRegistry"
```

---

### Task 2: 扩展 `ReadSkillTool`、`SkillCatalogInterceptor` 与契约测试

**Files:**
- Modify: `backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillCatalogInterceptor.java:40-46`
- Modify: `backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java:45`
- Modify: `backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/extension/ExtensionLayerTest.java:142-145`

**Interfaces:**
- Consumes: `FileSystemSkillRegistry.readSkill(String name, String reference)`（Task 1）
- Produces: `read_skill` 工具入参 `{ "skill_name": string (required), "reference": string (optional) }`

- [ ] **Step 1: 更新契约测试并补充 `ReadSkillTool` 与 `SkillCatalogInterceptor` 失败测试**

1. 在 `ToolSchemaContractTest.java:45` 将断言改为：
```java
check(new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory)), "read_skill", Set.of("skill_name", "reference"), Set.of("skill_name"));
```
2. 在 `FileSystemSkillRegistryTest.java` 新增测试方法 `readSkillToolReadsBodyAndReference()`：
```java
@Test
void readSkillToolReadsBodyAndReference() throws IOException {
    writeSkill("demo-skill", "Demo body", "intent-to-mql.md", "MQL rules");
    ReadSkillTool tool = new ReadSkillTool(new FileSystemSkillRegistry(tempDir));

    assertEquals("Demo body", tool.call("{\"skill_name\":\"demo-skill\"}").strip());
    assertEquals("MQL rules", tool.call("{\"skill_name\":\"demo-skill\",\"reference\":\"intent-to-mql.md\"}"));
}
```
3. 在 `ExtensionLayerTest.java` 的 `skillsInterceptorInjectsSkillCatalogAndReturnsFlux` 中增加断言：
```java
assertTrue(capturedRequest.get().getSystemMessage().getText().contains("reference"));
```

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f backend/pom.xml -pl tool,runtime -Dtest=ToolSchemaContractTest,FileSystemSkillRegistryTest,ExtensionLayerTest test`
Expected: FAIL（`ToolSchemaContractTest` 缺少 `reference` 属性、`readSkillToolReadsBodyAndReference` 未透传 `reference`、`ExtensionLayerTest` 缺少 `reference` 提示）

- [ ] **Step 3: 更新 `ReadSkillTool.java` 与 `SkillCatalogInterceptor.java`**

1. `ReadSkillTool.java`：
   - 更新 `DEFINITION` 的 description：`"按技能目录中的名称读取 SKILL.md 完整正文；传入可选的 reference 时读取该技能 references 目录下的指定参考文档。任务符合技能描述时先调用本工具，再按正文执行。"`
   - 更新 `ReadSkillArguments`：
     ```java
     private record ReadSkillArguments(
             @JsonProperty("skill_name")
             @ToolParam(description = "技能目录中的准确名称，不是文件路径或工具名称") String skillName,
             @JsonProperty("reference")
             @ToolParam(required = false, description = "可选，技能正文指引的 references 目录下的参考文档名，例如 intent-to-mql.md") String reference) { }
     ```
   - `call(String toolInput)` 调用 `skillRegistry.readSkill(input.skillName(), input.reference())`。
2. `SkillCatalogInterceptor.java`（第 40–46 行）：
   - 保留现有条款，将最后一行改为：
     `"技能正文指引了 references/ 参考文档时，可再次调用 read_skill 并传入对应的 reference 按需读取；未提供的附属文件或不能执行的脚本应说明限制，不要编造执行结果。"`

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f backend/pom.xml -pl tool,runtime -Dtest=ToolSchemaContractTest,FileSystemSkillRegistryTest,ExtensionLayerTest test`
Expected: PASS

- [ ] **Step 5: 提交 Task 2**

```bash
git add backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillCatalogInterceptor.java backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java backend/runtime/src/test/java/com/dataagent/runtime/extension/ExtensionLayerTest.java
git commit -m "feat(skills): expose optional reference parameter on read_skill"
```

---

### Task 3: 创建 `skills/dbt-mql-query/`（主干 `SKILL.md` + 4 份 `references/` 文档）并删除旧 `skills/dbt-metric-query/`

**Files:**
- Create: `skills/dbt-mql-query/SKILL.md`
- Create: `skills/dbt-mql-query/references/dbt-asset-derivation.md`
- Create: `skills/dbt-mql-query/references/intent-to-mql.md`
- Create: `skills/dbt-mql-query/references/mql-examples.md`
- Create: `skills/dbt-mql-query/references/dataset-sql-fallback.md`
- Delete: `skills/dbt-metric-query/SKILL.md`
- Test: `backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java`（新增针对真实 `./skills` 目录的加载验证）

**Interfaces:**
- Consumes: Task 1 & Task 2 的 `read_skill(skill_name, reference)` 能力、现有 `query_metrics` Schema（`backend/tool/src/main/resources/metric-platform/query-metrics.schema.json`）与 `query_sql` 工具
- Produces: 技能名 `dbt-mql-query` 及 4 份可按名读取的参考文档：`dbt-asset-derivation.md`、`intent-to-mql.md`、`mql-examples.md`、`dataset-sql-fallback.md`

- [ ] **Step 1: 创建 `skills/dbt-mql-query/SKILL.md` 与 4 份 `references/` 文档，删除 `skills/dbt-metric-query/SKILL.md`**

按 Spec 第 5.2 节逐一编写：
1. `skills/dbt-mql-query/SKILL.md`（~80–100 行）：
   - Front matter：`name: dbt-mql-query`，清晰的 `description`（覆盖基于 dbt 语义模型资产筛选所需资产、明确或由模型自主组织查询意图、按参考文档组装 MQL `query_metrics` 参数与执行，以及 `query_sql` 兜底边界）。
   - 四步主干流程：
     - Step 1 分析 dbt 已有模型定义（明确仅问可用维度时读 `dbt-asset-derivation.md` 推导后直接作答，无需 `environmentId` 也不进入 Step 4）；
     - Step 2 筛选本次所需资产；
     - Step 3 明确或生成查询意图（明确行粒度、指标集合、时间范围与粒度、过滤范围、排序与条数 5 要素，并纳入自主分析组织查询意图的 4 条硬规则：多期对比固定构建与口径、下钻归因先查总体再拆行且核对 `resultTruncated`、去重人数/比率总体单查不加总分组、缺维度不编造）；
     - Step 4 组装并执行 MQL（`query_metrics`）。
   - 硬性边界（`environmentId`/`metrics` 必填、不猜 UUID、`expectedBuildId` 续查、`DEPLOYMENT_CHANGED` 重做、401/403 处置且 403 禁止切 `query_sql`）。
   - 参考文档索引表：正文与索引表统一直接写纯文件名（不带 `references/` 前缀），明确 `read_skill(skill_name="dbt-mql-query", reference="<文件名>")` 调用方式及 4 份文档的触发条件。
2. `skills/dbt-mql-query/references/dbt-asset-derivation.md`：完整承接并结构化原 `SKILL.md` 的“从 Git YAML 推导维度”逻辑（新版/旧版 YAML、指标类型溯源、本地与跨模型实体路径、基数防放大、时间维度 `metric_time__<grain>` 与普通业务日期、多指标共享与对齐）。
3. `skills/dbt-mql-query/references/intent-to-mql.md`：聚焦“已明确的 5 要素查询意图 → `query_metrics` JSON 参数”的字段映射、校验约束（对照 `query-metrics.schema.json`）、多期/下钻/总体查询的参数落法，以及回执解读规范。
4. `skills/dbt-mql-query/references/mql-examples.md`：包含总量、趋势、排名 Top N、跨指标 `bindings` 对齐、`mode: "EXPLAIN"` SQL 解释、以及“两期对比 + 维度下钻归因”自主分析组合示例（全部严格符合 `query-metrics.schema.json`）。
5. `skills/dbt-mql-query/references/dataset-sql-fallback.md`：完整承接原 `SKILL.md` 中“从仓库模型生成数据集查询”的 5 步规则，明确仅在 MQL 无法表达明细或自定义关联时使用。
6. 删除 `skills/dbt-metric-query/SKILL.md`（及空目录 `skills/dbt-metric-query/`）。

- [ ] **Step 2: 在 `FileSystemSkillRegistryTest.java` 中增加真实仓库 `./skills` 集成校验测试**

```java
@Test
void loadsWorkspaceDbtMqlQuerySkillAndAllReferences() throws IOException {
    Path workspaceSkills = Path.of("..", "..", "skills").toAbsolutePath().normalize();
    FileSystemSkillRegistry registry = new FileSystemSkillRegistry(workspaceSkills);

    String body = registry.readSkill("dbt-mql-query");
    assertTrue(body.contains("dbt-asset-derivation.md"));
    assertTrue(body.contains("intent-to-mql.md"));
    assertTrue(body.contains("mql-examples.md"));
    assertTrue(body.contains("dataset-sql-fallback.md"));
    assertFalse(registry.readSkill("dbt-mql-query", "dbt-asset-derivation.md").isBlank());
    assertFalse(registry.readSkill("dbt-mql-query", "intent-to-mql.md").isBlank());
    assertFalse(registry.readSkill("dbt-mql-query", "mql-examples.md").isBlank());
    assertFalse(registry.readSkill("dbt-mql-query", "dataset-sql-fallback.md").isBlank());
    assertThrows(IllegalArgumentException.class, () -> registry.readSkill("dbt-metric-query"));
}
```

- [ ] **Step 3: 运行测试确认通过**

Run: `mvn -f backend/pom.xml -pl tool -Dtest=FileSystemSkillRegistryTest test`
Expected: PASS

- [ ] **Step 4: 提交 Task 3**

```bash
git add skills/dbt-mql-query backend/tool/src/test/java/com/dataagent/tool/skills/FileSystemSkillRegistryTest.java
git rm -r skills/dbt-metric-query
git commit -m "feat(skills): replace dbt-metric-query with dbt-mql-query and references"
```

---

### Task 4: 同步更新 4 个关联 Skill 引用并做全量回归验证

**Files:**
- Modify: `skills/dbt-asset-discovery/SKILL.md:13,16`
- Modify: `skills/dbt-metric-analysis/SKILL.md:3,9,13`
- Modify: `skills/dbt-model-development/SKILL.md:13`
- Modify: `skills/metricflow-metric-development/SKILL.md:15`

**Interfaces:**
- Consumes: Task 3 中新注册的技能名 `dbt-mql-query`
- Produces: 全仓库一致的 Skill 交叉引用

- [ ] **Step 1: 更新 4 个关联 Skill 中的 `dbt-metric-query` 引用**

- `skills/dbt-asset-discovery/SKILL.md`：第 13、16 行将 `dbt-metric-query` 改为 `dbt-mql-query`。
- `skills/dbt-metric-analysis/SKILL.md`：第 3、9、13 行将 `dbt-metric-query` 改为 `dbt-mql-query`，并在第 13 行明确说明分析过程中需要由模型自主生成对比/下钻查询意图并组装 MQL 参数时，按 `dbt-mql-query` 指引调用 `query_metrics`。
- `skills/dbt-model-development/SKILL.md`：第 13 行将 `dbt-metric-query` 改为 `dbt-mql-query`。
- `skills/metricflow-metric-development/SKILL.md`：第 15 行将 `dbt-metric-query` 改为 `dbt-mql-query`。

- [ ] **Step 2: 全局检查无残留旧名称引用**

Run: `grep -rn --exclude-dir=.git --exclude-dir=target --exclude-dir=node_modules --exclude-dir=superpowers "dbt-metric-query" skills/ backend/`
Expected: 无任何输出（退出码 1）

- [ ] **Step 3: 运行 `tool` 与 `runtime` 模块全量测试**

Run: `mvn -f backend/pom.xml -pl tool,runtime test`
Expected: BUILD SUCCESS，所有测试通过

- [ ] **Step 4: 提交 Task 4**

```bash
git add skills/dbt-asset-discovery/SKILL.md skills/dbt-metric-analysis/SKILL.md skills/dbt-model-development/SKILL.md skills/metricflow-metric-development/SKILL.md
git commit -m "docs(skills): update cross-skill references to dbt-mql-query"
```
