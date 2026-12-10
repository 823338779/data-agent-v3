package com.dataagent.persistence.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import com.dataagent.persistence.entity.GitFileChangeEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 每次工具修改独立提交，不依赖聊天成功结束时的 checkpoint。 */
@Service
@RequiredArgsConstructor
public class PostgresGitChangeSetRepository implements GitChangeSetRepository {
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;
    private final GitFileChangePersistenceService gitFileChangePersistenceService;
    private final ChatSessionPersistenceService chatSessionPersistenceService;

    @Override
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Optional<GitChangeSet> find(UUID userId, String sessionId) {
        GitChangeSetEntity entity = gitChangeSetPersistenceService.find(userId, sessionId);
        if (entity == null) return Optional.empty();
        GitChangeSet changes = new GitChangeSet();
        changes.setSessionId(entity.getSessionId());
        changes.setChangeSetId(entity.getChangeSetId());
        changes.setRepositoryName(entity.getRepository());
        changes.setBranchName(entity.getBranch());
        changes.setBaseCommitSha(entity.getBaseCommitSha());
        changes.setStatus(GitChangeSet.Status.valueOf(entity.getStatus()));
        changes.setCommitMessage(entity.getCommitMessage());
        changes.setCommittedCommitSha(entity.getCommittedSha());
        changes.setCommitUrl(entity.getCommitUrl());
        gitFileChangePersistenceService.find(userId, sessionId).forEach(file -> changes.getFileChangesByPath().put(file.getPath(),
                new FileChange(file.getOriginalBlobSha(), file.getOriginalContent(), file.getCurrentContent())));
        return Optional.of(changes);
    }

    @Override
    @Transactional
    public void save(UUID userId, GitChangeSet changes) {
        // 同一会话的保存排队执行，包括第一次创建草稿。
        if (!chatSessionPersistenceService.lock(userId, changes.getSessionId())) throw new AccountException(404, "NOT_FOUND", "会话不存在");
        GitChangeSetEntity entity = new GitChangeSetEntity();
        entity.setUserId(userId);
        entity.setSessionId(changes.getSessionId());
        entity.setChangeSetId(changes.getChangeSetId());
        entity.setRepository(changes.getRepositoryName());
        entity.setBranch(changes.getBranchName());
        entity.setBaseCommitSha(changes.getBaseCommitSha());
        entity.setStatus(changes.getStatus().name());
        entity.setCommitMessage(changes.getCommitMessage());
        entity.setCommittedSha(changes.getCommittedCommitSha());
        entity.setCommitUrl(changes.getCommitUrl());
        gitChangeSetPersistenceService.saveChangeSet(entity);
        List<GitFileChangeEntity> entries = new ArrayList<>();
        changes.getFileChangesByPath().forEach((path, change) -> {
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
        gitFileChangePersistenceService.replace(userId, changes.getSessionId(), entries);
    }

    @Override
    public void delete(UUID userId, String sessionId) {
        gitChangeSetPersistenceService.deleteForSession(userId, sessionId);
    }
}
