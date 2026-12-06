package com.metricplatform.runtimeimpl.persistence.service;

import java.util.Optional;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import com.metricplatform.runtimeimpl.account.AccountFailure;
import com.metricplatform.runtimeimpl.git.GitChangeSet;
import com.metricplatform.runtimeimpl.git.GitChangeSetRepository;
import com.metricplatform.runtimeimpl.git.GitChangeSet.FileChange;
import com.metricplatform.runtimeimpl.persistence.entity.GitChangeSetEntity;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.GitChangeSetMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 每次工具修改独立提交，不依赖聊天成功结束时的 checkpoint。 */
@Service
@RequiredArgsConstructor
public class GitChangeSetStore implements GitChangeSetRepository {
    private final GitChangeSetMapper mapper;
    private final GitFileChangeService files;
    private final ChatSessionService sessions;

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<GitChangeSet> find(UUID userId, String sessionId) {
        GitChangeSetEntity entity = mapper.find(userId, sessionId);
        if (entity == null) return Optional.empty();
        GitChangeSet changes = new GitChangeSet();
        changes.setSessionId(entity.getSessionId());
        changes.setId(entity.getChangeSetId());
        changes.setRepository(entity.getRepository());
        changes.setBranch(entity.getBranch());
        changes.setBaseCommitSha(entity.getBaseCommitSha());
        changes.setStatus(GitChangeSet.Status.valueOf(entity.getStatus()));
        changes.setCommitMessage(entity.getCommitMessage());
        changes.setCommittedSha(entity.getCommittedSha());
        changes.setCommitUrl(entity.getCommitUrl());
        files.find(userId, sessionId).forEach(file -> changes.getFiles().put(file.getPath(),
                new FileChange(file.getOriginalBlobSha(), file.getOriginalContent(), file.getCurrentContent())));
        return Optional.of(changes);
    }

    @Transactional
    public void save(UUID userId, GitChangeSet changes) {
        // 同一会话的保存排队执行，包括第一次创建草稿。
        if (!sessions.lock(userId, changes.getSessionId())) throw new AccountFailure(404, "NOT_FOUND", "会话不存在");
        GitChangeSetEntity entity = new GitChangeSetEntity();
        entity.setUserId(userId);
        entity.setSessionId(changes.getSessionId());
        entity.setChangeSetId(changes.getId());
        entity.setRepository(changes.getRepository());
        entity.setBranch(changes.getBranch());
        entity.setBaseCommitSha(changes.getBaseCommitSha());
        entity.setStatus(changes.getStatus().name());
        entity.setCommitMessage(changes.getCommitMessage());
        entity.setCommittedSha(changes.getCommittedSha());
        entity.setCommitUrl(changes.getCommitUrl());
        if (mapper.updateChangeSet(entity) == 0) {
            mapper.insert(entity);
        }
        List<GitFileChangeEntity> entries = new ArrayList<>();
        changes.getFiles().forEach((path, change) -> {
            GitFileChangeEntity file = new GitFileChangeEntity();
            file.setUserId(userId);
            file.setSessionId(changes.getSessionId());
            file.setFileSequence(entries.size());
            file.setPath(path);
            file.setOriginalBlobSha(change.originalBlobSha());
            file.setOriginalContent(change.originalContent());
            file.setCurrentContent(change.currentContent());
            entries.add(file);
        });
        files.deleteForSession(userId, changes.getSessionId());
        files.saveBatch(entries);
    }

    public void delete(UUID userId, String sessionId) {
        mapper.deleteForSession(userId, sessionId);
    }
}
