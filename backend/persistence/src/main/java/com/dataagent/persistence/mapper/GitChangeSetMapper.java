package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitChangeSetMapper extends BaseMapper<GitChangeSetEntity> {
    @Insert("""
            INSERT INTO git_change_set(user_id, session_id, change_set_id, repository, branch, base_commit_sha,
                status, commit_message, committed_sha, commit_url)
            VALUES(#{userId}, #{sessionId}, #{changeSetId}, #{repositoryName}, #{branchName}, #{baseCommitSha},
                #{status}, #{commitMessage}, #{committedCommitSha}, #{commitUrl})
            ON CONFLICT (session_id) DO UPDATE SET change_set_id=EXCLUDED.change_set_id, repository=EXCLUDED.repository,
                branch=EXCLUDED.branch, base_commit_sha=EXCLUDED.base_commit_sha, status=EXCLUDED.status,
                commit_message=EXCLUDED.commit_message, committed_sha=EXCLUDED.committed_sha, commit_url=EXCLUDED.commit_url,
                created_at=CASE WHEN git_change_set.is_deleted THEN EXCLUDED.created_at ELSE git_change_set.created_at END,
                is_deleted=false
            WHERE git_change_set.user_id=EXCLUDED.user_id
            """)
    void saveChangeSet(GitChangeSetEntity row);
}
