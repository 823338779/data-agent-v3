# Maven、Spring Boot 与 Spring AI 迁移计划

> **For agentic workers:** 使用 superpowers:executing-plans 在当前会话执行，按复选框记录进度。

**Goal:** 将当前 Gradle 初始工程迁移为可构建、可启动的 Maven + Spring Boot + Spring AI 基础工程。

**Architecture:** 保留应用名、包名、Java 17 编译目标和启动类。使用 Spring Boot Parent 与 Spring AI BOM 管理依赖，先提供 Web 和通用 ChatClient 能力。

**Tech Stack:** Java 17、Maven 3.9.16、Spring Boot 4.2.0、Spring AI 2.1.0。

**Spec:** 用户请求“把这个项目改为 maven springboot springai 的仓库，后续会在仓库中做出对话 agent”。

## Global Constraints

- 仅修改 runtime-impl；开始迁移时该目录是上级 Git 仓库中的未跟踪项目，直接在此迁移以保留用户现有文件。
- 不新增对话业务、模型供应商、外部服务或密钥要求。
- 保留现有 Java 源码、测试及 Lombok、DevTools 依赖。
- 变更为构建配置和文档，沿用现有上下文测试，不增加重复框架实现的测试。

## Review Focus

- Boot 与 AI 版本兼容；Java 17 能构建并加载上下文。
- Wrapper 能下载固定版本的 Maven，打包产物能独立启动。
- 无模型配置时能够启动；文档明确当前尚未提供业务接口。
- Gradle 构建入口和说明清理完整；忽略 Maven 输出但保留 Wrapper。
- 不修改上级仓库、其他项目或全局 Maven 配置。

## Task 1: 迁移并验证基础工程

**Files:** 新增 pom.xml、README.md、Maven Wrapper；更新 .gitignore、.gitattributes；移除 Gradle 构建文件与生成说明。

**Interfaces:** 保留 RuntimeImplApplication.main(String[] args) 和 spring.application.name=runtime-impl。

- [x] 配置 Spring Boot Parent、Spring AI BOM、Web 与 ChatClient 依赖。
- [x] 生成 Maven Wrapper 并移除 Gradle Wrapper。
- [x] 使用 JDK 17 执行 `mvnw.cmd clean verify`，确认现有测试通过、可执行 JAR 生成。
- [x] 启动 JAR，确认 Web 服务监听并响应 HTTP 请求后停止验证进程。
- [x] 检查依赖树、文件范围、Gradle 残留和文档，记录验证结果。

## 验证结果

- JDK 17.0.19 下 `mvnw.cmd -B -ntp clean verify` 成功，测试 1 项，失败 0、错误 0、跳过 0。
- 可执行 JAR 使用 JDK 17 独立启动，Tomcat 监听本地随机端口，HTTP 根路径返回预期的 404；验证后停止进程。
- 依赖树确认 Spring Boot 4.2.0、Spring AI 2.1.0、Spring Framework 7.1.0；输出位于被忽略的 target/dependency-tree.txt。
- Maven Wrapper 3.3.4 固定下载 Maven 3.9.16；target/ 和旧 .gradle/ 本地缓存被忽略，Wrapper 文件可被 Git 跟踪。
- 决策：只引入通用 ChatClient，不绑定模型供应商；接入真实模型时还需添加相应 Starter 和环境配置。
- 独立只读审查未发现严重或重要问题；已修正文档中 JUnit 版本称呼，统一写为 JUnit Jupiter。
- 验证字节码版本为 61（Java 17），打包产物包含 Spring AI，未包含 Lombok、DevTools。
- 迁移期间外部创建了本目录的 .git，保留现状；本次未执行 Git 初始化、暂存或提交操作。
