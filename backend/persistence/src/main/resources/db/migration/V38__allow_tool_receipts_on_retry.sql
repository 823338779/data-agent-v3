-- 失败后重跑同一批次时，每个 Run 单独保留一次工具回执。
DROP INDEX chat_tool_receipt_once;
CREATE UNIQUE INDEX chat_tool_receipt_once ON chat_message
    (chat_request_position, (payload::jsonb #>> '{parts,0,id}'), run_id)
    WHERE chat_request_position IS NOT NULL;
