package com.datagent.api;

import com.datagent.tool.git.ModelingGitRepository;
import com.datagent.persistence.SessionStore.Binding;
import com.datagent.persistence.mapper.ModelingSessionMapper;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 用同一创建请求恢复远端任务分支，网络 I/O 在数据库短事务之间。 */
@Service
@RequiredArgsConstructor
public class ModelingSessionService {
    /** 按创建键查找唯一会话及其基线。 */
    private final ModelingSessionMapper sessions;
    /** 托管服务无关的 Git 访问。 */
    private final ModelingGitRepository git;

    public String create(String agent, String branch, UUID key) {
        return create(agent, branch, key, com.datagent.persistence.SessionStore.OWNER);
    }

    public String create(String agent, String branch, UUID key, String loginName) {
        if (branch == null || branch.isBlank() || key == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择起点分支并提供创建请求标识");
        Binding binding = sessions.byRequest(agent, key);
        if (binding == null) {
            String sha = git.head(branch);
            if (sha == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "起点分支不存在");
            sessions.reserve(UUID.randomUUID().toString(), agent, key, git.repository(), branch, sha, loginName);
            binding = sessions.byRequest(agent, key);
        }
        if (!binding.baseBranch().equals(branch)) throw new ResponseStatusException(HttpStatus.CONFLICT, "同一创建请求不能更换起点分支");
        git.checkBinding(binding);
        if (!binding.branchReady()) {
            git.createBranch(binding);
            sessions.ready(binding.id());
        }
        return binding.id();
    }
}
