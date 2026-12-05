package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.GitChangeSetEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitChangeSetMapper extends BaseMapper<GitChangeSetEntity> {
    @Insert("""
            INSERT INTO git_change_set (session_id, change_set_id, repository, branch, base_commit_sha,
                status, commit_message, committed_sha, commit_url)
            VALUES (#{sessionId}, #{changeSetId}, #{repository}, #{branch}, #{baseCommitSha},
                #{status}, #{commitMessage}, #{committedSha}, #{commitUrl})
            ON CONFLICT (session_id) DO UPDATE SET change_set_id = EXCLUDED.change_set_id,
                repository = EXCLUDED.repository, branch = EXCLUDED.branch, base_commit_sha = EXCLUDED.base_commit_sha,
                status = EXCLUDED.status, commit_message = EXCLUDED.commit_message,
                committed_sha = EXCLUDED.committed_sha, commit_url = EXCLUDED.commit_url, updated_at = CURRENT_TIMESTAMP
            """)
    void save(GitChangeSetEntity entity);
}
