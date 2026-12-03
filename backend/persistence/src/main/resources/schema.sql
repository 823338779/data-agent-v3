-- 检查点列保留旧版本数据，用于迁移到框架的 GraphCheckpoint。
CREATE TABLE IF NOT EXISTS chat_session (
    id UUID PRIMARY KEY,
    title VARCHAR NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    checkpoint_id VARCHAR,
    node_id VARCHAR,
    next_node_id VARCHAR,
    state_data BYTEA
);
COMMENT ON COLUMN chat_session.id IS '会话标识，也用作框架 threadId';
COMMENT ON COLUMN chat_session.title IS '侧栏显示的会话标题';
COMMENT ON COLUMN chat_session.updated_at IS '最后一次成功写入的时间';
COMMENT ON COLUMN chat_session.checkpoint_id IS '最近一次完成对话的检查点标识';
COMMENT ON COLUMN chat_session.node_id IS '检查点当前节点';
COMMENT ON COLUMN chat_session.next_node_id IS '检查点后继节点';
COMMENT ON COLUMN chat_session.state_data IS '由框架序列化的完整对话状态';

-- 保留旧版基础表和索引用于导入，2.1.0.1 PostgresSaver 启动后会补齐新版结构。
CREATE TABLE IF NOT EXISTS GraphThread (
    thread_id UUID PRIMARY KEY,
    thread_name VARCHAR(255),
    is_released BOOLEAN DEFAULT FALSE NOT NULL
);
CREATE TABLE IF NOT EXISTS GraphCheckpoint (
    checkpoint_id UUID PRIMARY KEY,
    parent_checkpoint_id UUID,
    thread_id UUID NOT NULL REFERENCES GraphThread(thread_id) ON DELETE CASCADE,
    node_id VARCHAR(255),
    next_node_id VARCHAR(255),
    state_data JSONB NOT NULL,
    state_content_type VARCHAR(100) NOT NULL,
    saved_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_lg4jcheckpoint_thread_id ON GraphCheckpoint(thread_id);
CREATE INDEX IF NOT EXISTS idx_lg4jcheckpoint_thread_id_saved_at_desc ON GraphCheckpoint(thread_id, saved_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS idx_unique_lg4jthread_thread_name_unreleased
    ON GraphThread(thread_name) WHERE is_released = FALSE;

-- 仅在框架没有该会话的检查点时导入旧状态，后续启动不能覆盖较新的节点状态。
INSERT INTO GraphThread (thread_id, thread_name)
SELECT id, id::text FROM chat_session WHERE state_data IS NOT NULL
ON CONFLICT (thread_name) WHERE is_released = FALSE DO NOTHING;
INSERT INTO GraphCheckpoint (checkpoint_id, thread_id, node_id, next_node_id, state_data, state_content_type)
SELECT s.checkpoint_id::uuid, t.thread_id, s.node_id, s.next_node_id,
    jsonb_build_object('binaryPayload', replace(encode(s.state_data, 'base64'), E'\n', '')), 'application/json'
FROM chat_session s JOIN GraphThread t ON t.thread_name = s.id::text AND NOT t.is_released
WHERE s.state_data IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM GraphCheckpoint c WHERE c.thread_id = t.thread_id)
ON CONFLICT (checkpoint_id) DO NOTHING;

-- 每轮请求有唯一标识，网络重试时可以返回原有结果。
CREATE TABLE IF NOT EXISTS chat_turn (
    sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES chat_session(id),
    request_id UUID NOT NULL,
    question TEXT NOT NULL,
    answer TEXT NOT NULL,
    tool_calls TEXT NOT NULL,
    UNIQUE(session_id, request_id)
);
COMMENT ON COLUMN chat_turn.sequence IS '展示对话轮次的稳定顺序';
COMMENT ON COLUMN chat_turn.session_id IS '所属会话标识';
COMMENT ON COLUMN chat_turn.request_id IS '客户端生成的本轮请求标识';
COMMENT ON COLUMN chat_turn.question IS '用户发送的原始消息';
COMMENT ON COLUMN chat_turn.answer IS 'Agent 的最终回复';

COMMENT ON COLUMN chat_turn.tool_calls IS '按完成顺序保存工具标识、名称、参数、结束状态和返回值';

CREATE TABLE IF NOT EXISTS chat_memory (
    id INT PRIMARY KEY CHECK (id = 1),
    content VARCHAR NOT NULL,
    revision BIGINT NOT NULL
);
INSERT INTO chat_memory (id, content, revision)
VALUES (1, '', 0) ON CONFLICT (id) DO NOTHING;
