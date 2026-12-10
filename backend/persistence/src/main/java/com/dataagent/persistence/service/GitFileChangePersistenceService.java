package com.dataagent.persistence.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.GitFileChangeEntity;
import com.dataagent.persistence.mapper.GitFileChangeMapper;
import org.springframework.stereotype.Service;

/** 按账号和会话读写草稿文件明细。 */
@Service
public class GitFileChangePersistenceService extends ServiceImpl<GitFileChangeMapper, GitFileChangeEntity> {
    public List<GitFileChangeEntity> find(UUID userId, String sessionId) {
        return list(forSession(userId, sessionId).orderByAsc(GitFileChangeEntity::getFileSequence));
    }

    /** 调用方已锁定会话行，只替换内容或序号发生变化的文件。 */
    public void replace(UUID userId, String sessionId, List<GitFileChangeEntity> files) {
        Set<GitFileChangeEntity> previous = new HashSet<>(find(userId, sessionId));
        Set<GitFileChangeEntity> next = new HashSet<>(files);
        List<Long> removed = previous.stream().filter(file -> !next.contains(file)).map(GitFileChangeEntity::getFileChangeId).toList();
        if (!removed.isEmpty()) removeBatchByIds(removed);
        List<GitFileChangeEntity> added = files.stream().filter(file -> !previous.contains(file)).toList();
        if (!added.isEmpty()) saveBatch(added);
    }

    private static LambdaQueryWrapper<GitFileChangeEntity> forSession(UUID userId, String sessionId) {
        return Wrappers.lambdaQuery(GitFileChangeEntity.class)
                .eq(GitFileChangeEntity::getUserId, userId)
                .eq(GitFileChangeEntity::getSessionId, sessionId);
    }
}
