ALTER TABLE chat_checkpoint
    ADD COLUMN pending_question jsonb CHECK (jsonb_typeof(pending_question) = 'object');

UPDATE chat_checkpoint
SET pending_question = (workflow_state->'chatPending') - 'workflowInvitation' - 'reviews'
WHERE workflow_state ? 'chatPending'
  AND workflow_state #>> '{chatPending,workflowInvitation}' IS DISTINCT FROM 'true'
  AND workflow_state #>> '{chatOrigin,invitedWorkflow}' IS NULL;

-- 较早版本把普通 ask_user 的原始工具批次单独保存。迁移后直接从聊天消息续答。
UPDATE chat_checkpoint
SET model_messages = workflow_state #> '{child,messages}',
    pending_question = jsonb_build_object('options', '[]'::jsonb) || ((workflow_state->'pendingQuestion') - 'reviews')
WHERE workflow_state->>'nextNode' = '__chat_ask_user__'
  AND workflow_state ? 'pendingQuestion'
  AND NOT (workflow_state ?| ARRAY['chatPending', 'startWorkflow', 'requestedWorkflow'])
  AND workflow_state #>> '{child,interruption,toolName}' = 'ask_user';

-- 过期邀请只保留展示给用户的助手正文，移除未完成的工具调用。
UPDATE chat_checkpoint
SET model_messages = jsonb_set(model_messages, '{-1,parts}', jsonb_build_array(
        jsonb_build_object('type', 'text', 'attributes', '{}'::jsonb, 'text', concat_ws(chr(10),
            (SELECT nullif(string_agg(part->>'text', '' ORDER BY position), '')
             FROM jsonb_array_elements(model_messages #> '{-1,parts}') WITH ORDINALITY AS parts(part, position)
             WHERE part->>'type' = 'text'),
            workflow_state #>> '{chatPending,question}'))))
WHERE workflow_state ? 'chatPending'
  AND (workflow_state #>> '{chatPending,workflowInvitation}' = 'true'
       OR workflow_state #>> '{chatOrigin,invitedWorkflow}' IS NOT NULL);

ALTER TABLE chat_checkpoint DROP COLUMN workflow_state;
