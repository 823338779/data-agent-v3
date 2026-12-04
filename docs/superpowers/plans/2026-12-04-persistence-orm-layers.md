# 对话持久化 ORM 分层

保留已发布的 PostgreSQL 迁移与 API。三个表分别使用注解实体、BaseMapper 和 ServiceImpl；ConversationStore 只负责跨表事务。

- [x] 增加真实 PostgreSQL 测试：通过各表的 MyBatis-Plus Service 验证实体映射、写入与关联。
- [x] 用 Lambda 条件替换普通查询和状态更新；会话原子插入、会话和活动 Run 加锁继续使用绑定参数的原生 SQL。
- [x] 重跑完整测试，确认历史恢复、工具记录和事务失败处理不变。不提交或推送。

验收：Maven clean verify 通过 42 项测试，含三表映射、真实 PostgreSQL 重启恢复与失败事务。数据库迁移与对话 API 未改动。
