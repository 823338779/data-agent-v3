ALTER TABLE git_change_set
    ADD COLUMN change_set_id varchar(36),
    ADD COLUMN repository text,
    ADD COLUMN branch text,
    ADD COLUMN base_commit_sha varchar(64),
    ADD COLUMN status varchar(16),
    ADD COLUMN commit_message text,
    ADD COLUMN committed_sha varchar(64),
    ADD COLUMN commit_url text;

UPDATE git_change_set SET
    change_set_id = state_data ->> 'id',
    repository = state_data ->> 'repository',
    branch = state_data ->> 'branch',
    base_commit_sha = state_data ->> 'baseCommitSha',
    status = state_data ->> 'status',
    commit_message = state_data ->> 'commitMessage',
    committed_sha = state_data ->> 'committedSha',
    commit_url = state_data ->> 'commitUrl';

CREATE TABLE git_file_change (
    session_id varchar(100) NOT NULL REFERENCES git_change_set (session_id) ON DELETE CASCADE,
    file_sequence integer NOT NULL,
    path text NOT NULL,
    original_blob_sha varchar(64),
    original_content text,
    current_content text,
    PRIMARY KEY (session_id, file_sequence)
);

INSERT INTO git_file_change (session_id, file_sequence, path, original_blob_sha, original_content, current_content)
SELECT changes.session_id, (file.ordinality - 1)::integer, file.path,
    file.content ->> 'originalBlobSha', file.content ->> 'originalContent', file.content ->> 'currentContent'
FROM git_change_set changes,
    LATERAL jsonb_each(changes.state_data -> 'files') WITH ORDINALITY AS file(path, content, ordinality);

ALTER TABLE git_change_set
    ALTER COLUMN change_set_id SET NOT NULL,
    ALTER COLUMN repository SET NOT NULL,
    ALTER COLUMN branch SET NOT NULL,
    ALTER COLUMN base_commit_sha SET NOT NULL,
    ALTER COLUMN status SET NOT NULL,
    DROP COLUMN state_data;

COMMENT ON TABLE git_file_change IS '修改集文件明细，按编辑顺序保存';
COMMENT ON COLUMN git_file_change.original_content IS '原始完整文本；NULL 表示新文件，空字符串表示空文件';
COMMENT ON COLUMN git_file_change.current_content IS '修改后完整文本；NULL 表示删除，空字符串表示空文件';
