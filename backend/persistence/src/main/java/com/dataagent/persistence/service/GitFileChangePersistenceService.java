package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.persistence.entity.GitFileChangeEntity;
import com.dataagent.persistence.mapper.GitFileChangeMapper;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 按账号和会话读写草稿文件明细。 */
@Service
@RequiredArgsConstructor
public class GitFileChangePersistenceService {
    private final GitFileChangeMapper mapper;

    public List<GitFileChangeEntity> find(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(GitFileChangeEntity::getUserId, userId)
                .eq(GitFileChangeEntity::getSessionId, sessionId)
                .orderByAsc(GitFileChangeEntity::getFileSequence)
                .list();
    }

    /** 调用方已锁定会话行，只替换内容或序号发生变化的文件。 */
    public void replace(UUID userId, String sessionId, List<GitFileChangeEntity> files) {
        Set<GitFileChangeEntity> previous = new HashSet<>(find(userId, sessionId));
        Set<GitFileChangeEntity> next = new HashSet<>(files);
        List<Long> removed = previous.stream().filter(file -> !next.contains(file)).map(GitFileChangeEntity::getFileChangeId).toList();
        if (!removed.isEmpty()) mapper.deleteByIds(removed);
        List<GitFileChangeEntity> added = files.stream().filter(file -> !previous.contains(file)).toList();
        for (GitFileChangeEntity file : added) {
            mapper.insert(file);
        }
    }
}
