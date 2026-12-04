-- 早期快照可能以非消息事件为边界。V5 已定位该边界内最后一条消息，沿用它的 seq。
UPDATE chat_checkpoint
SET history_seq = (last_history_message ->> 'seq')::bigint
WHERE history_seq <> (last_history_message ->> 'seq')::bigint;

ALTER TABLE chat_checkpoint DROP COLUMN last_history_message;
COMMENT ON COLUMN chat_checkpoint.history_seq IS '快照覆盖的最后一条历史消息的 seq，恢复时从该序号之后读取';
