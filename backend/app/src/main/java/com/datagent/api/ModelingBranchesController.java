package com.datagent.api;

import com.datagent.tool.git.ModelingGitRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 供建模会话选择起点分支，沿用现有 OWNER 认证。 */
@RestController
@RequiredArgsConstructor
public class ModelingBranchesController {
    static final String BRANCHES = "/api/modeling/branches";
    /** 只访问部署方绑定的仓库。 */
    private final ModelingGitRepository git;
    record Branches(List<String> branches) {}
    @GetMapping(BRANCHES)
    public Branches branches() { return new Branches(git.branches()); }
}
