-- 会话查询已按 user_id 直接访问业务表，移除未使用的会话属性索引表。
DROP TABLE ai_session_index;
