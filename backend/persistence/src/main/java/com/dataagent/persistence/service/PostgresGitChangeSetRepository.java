package com.dataagent.persistence.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetStatus;
import com.dataagent.model.git.GitFileChange;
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
        GitChangeSet changeSet = new GitChangeSet();
        changeSet.setSessionId(entity.getSessionId());
        changeSet.setChangeSetId(entity.getChangeSetId());
        changeSet.setRepositoryName(entity.getRepositoryName());
        changeSet.setBranchName(entity.getBranchName());
        changeSet.setBaseCommitSha(entity.getBaseCommitSha());
        changeSet.setStatus(GitChangeSetStatus.valueOf(entity.getStatus()));
        changeSet.setCommitMessage(entity.getCommitMessage());
        changeSet.setCommittedCommitSha(entity.getCommittedCommitSha());
        changeSet.setCommitUrl(entity.getCommitUrl());
        gitFileChangePersistenceService.find(userId, sessionId).forEach(file -> changeSet.getFileChangesByPath().put(file.getFilePath(),
                new GitFileChange(file.getOriginalBlobSha(), file.getOriginalContent(), file.getCurrentContent())));
        return Optional.of(changeSet);
    }

    @Override
    @Transactional
    public void save(UUID userId, GitChangeSet changeSet) {
        // 同一会话的保存排队执行，包括第一次创建草稿。
        if (!chatSessionPersistenceService.lock(userId, changeSet.getSessionId())) throw new AccountException(404, "NOT_FOUND", "会话不存在");
        GitChangeSetEntity entity = new GitChangeSetEntity();
        entity.setUserId(userId);
        entity.setSessionId(changeSet.getSessionId());
        entity.setChangeSetId(changeSet.getChangeSetId());
        entity.setRepositoryName(changeSet.getRepositoryName());
        entity.setBranchName(changeSet.getBranchName());
        entity.setBaseCommitSha(changeSet.getBaseCommitSha());
        entity.setStatus(changeSet.getStatus().name());
        entity.setCommitMessage(changeSet.getCommitMessage());
        entity.setCommittedCommitSha(changeSet.getCommittedCommitSha());
        entity.setCommitUrl(changeSet.getCommitUrl());
        gitChangeSetPersistenceService.saveChangeSet(entity);
        List<GitFileChangeEntity> entries = new ArrayList<>();
        changeSet.getFileChangesByPath().forEach((path, change) -> {
            GitFileChangeEntity file = new GitFileChangeEntity();
            file.setUserId(userId);
            file.setSessionId(changeSet.getSessionId());
            file.setFileSequence(entries.size());
            file.setFilePath(path);
            file.setOriginalBlobSha(change.originalBlobSha());
            file.setOriginalContent(change.originalContent());
            file.setCurrentContent(change.currentContent());
            entries.add(file);
        });
        gitFileChangePersistenceService.replace(userId, changeSet.getSessionId(), entries);
    }

    @Override
    public void delete(UUID userId, String sessionId) {
        gitChangeSetPersistenceService.deleteForSession(userId, sessionId);
    }
}
