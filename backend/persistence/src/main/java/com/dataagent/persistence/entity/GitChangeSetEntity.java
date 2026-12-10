package com.dataagent.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** 当前会话的代码修改集元数据，文件内容保存在明细表。 */
@Data
@EqualsAndHashCode(callSuper = false)
@TableName("git_change_set")
public class GitChangeSetEntity extends BaseEntity {
    @TableId
    private String sessionId;
    private String changeSetId;
    @TableField("repository")
    private String repositoryName;
    @TableField("branch")
    private String branchName;
    private String baseCommitSha;
    private String status;
    private String commitMessage;
    @TableField("committed_sha")
    private String committedCommitSha;
    private String commitUrl;

    @Override
    @EqualsAndHashCode.Include
    public UUID getUserId() {
        return super.getUserId();
    }
}
