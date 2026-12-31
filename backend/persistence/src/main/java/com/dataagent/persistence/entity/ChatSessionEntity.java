package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.persistence.ConversationSummary;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** 会话标题及活动时间。 */
@Getter
@Setter
@TableName("chat_session")
public class ChatSessionEntity extends BaseEntity {
    /** 会话标识，由客户端分配。 */
    @TableId(type = IdType.INPUT)
    private String sessionId;

    /** 从第一条提问生成的会话标题。 */
    private String title;
    private UUID odsSourceId;
    private Long odsScopeVersion;
    private String gitRepository;
    private String gitBranch;

    public GitRepositoryBranch gitSelection() {
        return gitRepository == null ? null : new GitRepositoryBranch(gitRepository, gitBranch);
    }

    public ConversationSummary toSummary() {
        return new ConversationSummary(sessionId, title, getUpdatedAt(), gitSelection());
    }
}
