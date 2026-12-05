package com.metricplatform.runtimeimpl.persistence.service;

import java.util.List;
import java.util.UUID;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.GitFileChangeMapper;
import org.springframework.stereotype.Service;

/** 按账号和会话读写草稿文件明细。 */
@Service
public class GitFileChangeService extends ServiceImpl<GitFileChangeMapper, GitFileChangeEntity> {
    public List<GitFileChangeEntity> find(UUID userId, String sessionId) {
        return list(forSession(userId, sessionId).orderByAsc(GitFileChangeEntity::getFileSequence));
    }

    public void deleteForSession(UUID userId, String sessionId) {
        remove(forSession(userId, sessionId));
    }

    private static LambdaQueryWrapper<GitFileChangeEntity> forSession(UUID userId, String sessionId) {
        return Wrappers.lambdaQuery(GitFileChangeEntity.class)
                .eq(GitFileChangeEntity::getUserId, userId)
                .eq(GitFileChangeEntity::getSessionId, sessionId);
    }
}
