-- 将 chat_checkpoint 收敛为每个会话仅保留一条当前未删除快照，消除全量追加膨胀。
WITH ranked AS (
    SELECT c.checkpoint_id,
           ROW_NUMBER() OVER (
               PARTITION BY c.user_id, c.session_id
               ORDER BY (EXISTS (
                   SELECT 1 FROM chat_run r
                   WHERE r.user_id = c.user_id
                     AND r.session_id = c.session_id
                     AND r.run_id = c.run_id
                     AND r.status = 'COMPLETED'
                     AND NOT r.is_deleted
               )) DESC,
               c.checkpoint_id DESC
           ) AS rn
    FROM chat_checkpoint c
    WHERE NOT c.is_deleted
)
DELETE FROM chat_checkpoint
WHERE checkpoint_id IN (SELECT checkpoint_id FROM ranked WHERE rn > 1);

DROP INDEX IF EXISTS chat_checkpoint_latest;
CREATE UNIQUE INDEX chat_checkpoint_one_per_session
    ON chat_checkpoint(user_id, session_id)
    WHERE NOT is_deleted;
