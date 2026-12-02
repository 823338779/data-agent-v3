package com.datagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.*;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.ObjectTypeHandler;

/** agent_session 对应的持久化实体。 */
@Getter
@Setter
@TableName(value = "agent_session", autoResultMap = true)
public class SessionEntity extends BaseEntity {
    /** 创建会话的稳定账号主键。 */
    private String accountId;
    /** 创建时经认证的登录名。 */
    private String loginName;
    /** 会话业务模式。 */
    private String mode;
    /** 最近一次成功发布的框架检查点。 */
    private String graphCheckpointId;
    /** 会话 UUID。 */
    @TableId(type = IdType.INPUT)
    private String id;
    /** 绑定的 Agent 标识。 */
    private String agentKey;
    /** 创建时选择的指标平台环境标识，旧会话无绑定。 */
    @TableField(typeHandler = ObjectTypeHandler.class, updateStrategy = FieldStrategy.NEVER)
    private UUID environmentId;
    /** 建模会话的任务分支已在远端创建。 */
    private Boolean branchReady;
    /** 正在占用会话的运行标识。 */
    private String activeRunId;
}
