-- 澄清回复的回执保存在回复 Run 下，工具调用仍属于发起提问的 Run。
ALTER TABLE chat_message ALTER COLUMN chat_request_position SET EXPRESSION AS (
    COALESCE(payload::jsonb #>> '{parts,0,attributes,runtime.toolOriginRun}', metadata::jsonb ->> 'runId')
    || ':' || (payload::jsonb #>> '{metadata,assistantMessageSequence}')
);
