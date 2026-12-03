-- 会话行同时保存最近一次完整对话的框架检查点。
CREATE TABLE IF NOT EXISTS chat_session (
    id UUID PRIMARY KEY,
    title VARCHAR NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    checkpoint_id VARCHAR,
    node_id VARCHAR,
    next_node_id VARCHAR,
    state_data BLOB
);
COMMENT ON COLUMN chat_session.id IS '会话标识，也用作框架 threadId';
COMMENT ON COLUMN chat_session.title IS '侧栏显示的会话标题';
COMMENT ON COLUMN chat_session.updated_at IS '最后一次成功写入的时间';
COMMENT ON COLUMN chat_session.checkpoint_id IS '最近一次完成对话的检查点标识';
COMMENT ON COLUMN chat_session.node_id IS '检查点当前节点';
COMMENT ON COLUMN chat_session.next_node_id IS '检查点后继节点';
COMMENT ON COLUMN chat_session.state_data IS '由框架序列化的完整对话状态';

-- 每轮请求有唯一标识，网络重试时可以返回原有结果。
CREATE TABLE IF NOT EXISTS chat_turn (
    sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES chat_session(id),
    request_id UUID NOT NULL,
    question CLOB NOT NULL,
    answer CLOB NOT NULL,
    tool_calls CLOB NOT NULL,
    UNIQUE(session_id, request_id)
);
COMMENT ON COLUMN chat_turn.sequence IS '展示对话轮次的稳定顺序';
COMMENT ON COLUMN chat_turn.session_id IS '所属会话标识';
COMMENT ON COLUMN chat_turn.request_id IS '客户端生成的本轮请求标识';
COMMENT ON COLUMN chat_turn.question IS '用户发送的原始消息';
COMMENT ON COLUMN chat_turn.answer IS 'Agent 的最终回复';

COMMENT ON COLUMN chat_turn.tool_calls IS '按完成顺序保存工具标识、名称、参数、结束状态和返回值';

CREATE TABLE IF NOT EXISTS chat_artifact (
    id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES chat_session(id),
    filename VARCHAR NOT NULL,
    content BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS chat_memory (
    id INT PRIMARY KEY CHECK (id = 1),
    content VARCHAR NOT NULL,
    revision BIGINT NOT NULL
);
INSERT INTO chat_memory (id, content, revision)
SELECT 1, '', 0 WHERE NOT EXISTS (SELECT 1 FROM chat_memory WHERE id = 1);
