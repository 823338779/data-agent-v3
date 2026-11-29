package com.datagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.*;
import java.util.UUID;
import org.apache.ibatis.type.ObjectTypeHandler;
import lombok.Getter;
import lombok.Setter;

/** 已成功的会话内历史压缩检查点。 */
@Getter
@Setter
@TableName(value = "agent_context_checkpoint", autoResultMap = true)
public class ContextCheckpointEntity extends BaseEntity {
    /** 会话主键。 */
    @TableId(type = IdType.INPUT)
    private String sessionId;
    /** 已纳入摘要的最后一个成功轮次。 */
    private int throughTurn;
    /** 与原消息分开存储的摘要。 */
    private String summary;
    /** 摘要中资产证据所属构建，独立重建的无资产摘要可以清空旧绑定。 */
    @TableField(typeHandler = ObjectTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private UUID assetBuildId;
    /** 摘要协议版本。 */
    private int formatVersion;
}
