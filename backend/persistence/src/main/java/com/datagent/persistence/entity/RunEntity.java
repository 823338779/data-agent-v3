package com.datagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.*;
import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.type.ObjectTypeHandler;
import lombok.Getter;
import lombok.Setter;

/** agent_run 对应的持久化实体。 */
@Getter
@Setter
@TableName(value = "agent_run", autoResultMap = true)
public class RunEntity extends BaseEntity {
    /** 运行 UUID。 */
    @TableId(type = IdType.INPUT)
    private String id;
    /** 所属会话。 */
    private String sessionId;
    /** 会话内从一开始的轮次序号。 */
    private Integer turnNo;
    /** 运行当前状态。 */
    private String status;
    /** 本轮模型见过的资产构建标识，包含从同一会话历史继承的证据。 */
    @TableField(typeHandler = ObjectTypeHandler.class)
    private UUID assetBuildId;
    /** 本轮及继承的资产证据使用的模型上下文格式，旧资产工具产生的回答为空。 */
    private Integer assetContextFormat;
    /** 仍在运行时，关闭补充入口的原因。 */
    private String steerCloseReason;
    /** 失败或中断原因。 */
    private String failure;
    /** 运行创建时间。 */
    private Instant startedAt;
    /** 运行结束时间。 */
    private Instant endedAt;
}
