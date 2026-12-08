# Saver 账号身份 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans. Steps use checkbox syntax.

**Goal:** 所有用户级 Saver 操作显式接收本次身份。
**Architecture:** HTTP 认证创建不可变身份，单次 Run 显式向下传递；Spring 事务代理直接实现 Saver。
**Tech Stack:** Java、Spring、PostgreSQL、JUnit。
**Spec:** docs/superpowers/specs/2026-12-07-saver-account-identity-design.md

## Global Constraints

不改 HTTP、SSE、库表、检查点格式及事务边界；身份仅包含本地 userId。

## Review Focus

错误账号、异步工具回执、两种取消时机、待答问题恢复和事务回滚。

### Task 1: 迁移身份调用链并保持原有行为

- [x] 在 MultiAccountIsolationIT 让两种身份共用同一个 Saver，验证归属；先确认旧接口不支持。
- [x] 在 model 增加 AccountIdentity；修改 Saver、PostgresSaver、ReactAgent、ChatService 和 ChatController，移除包装及构造绑定。
- [x] 迁移受影响的测试；验证待答问题恢复、取消、短事务和失败回滚。
- [x] 在云端执行完整后端 verify，检查差异，无推送。

## 验证记录

- Maven verify：常规后端测试 115 项通过。
- 云端无 Docker。在隔离副本使用临时 PostgreSQL 14.22 运行 21 项持久化用例，再以显式 Mockito agent 运行 1 项跨 JVM 的 HTTP 重启用例，均通过。临时测试适配未纳入项目。
- 人工复核：身份从已认证账号进入，不进入模型或 checkpoint；现有事务和归属查询不变。
