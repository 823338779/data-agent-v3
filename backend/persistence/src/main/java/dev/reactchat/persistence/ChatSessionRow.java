package dev.reactchat.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 映射 chat_session 表。 */
@Getter
@Setter
@TableName(ChatSessionRow.TABLE_NAME)
public class ChatSessionRow {
    static final String TABLE_NAME = "chat_session";

    /** 会话标识，与 Agent threadId 一致。 */
    @TableId(type = IdType.INPUT)
    private UUID id;

    /** 会话列表显示的标题。 */
    private String title;

    /** 最后一次成功写入的时间。 */
    private OffsetDateTime updatedAt;

    /** 最近一次成功提交的检查点标识。 */
    private String checkpointId;

    /** 检查点中的当前图节点。 */
    private String nodeId;

    /** 检查点中的下一图节点。 */
    private String nextNodeId;

    /** 图框架序列化后的状态，空值表示会话还没有成功轮次。 */
    private byte[] stateData;
}
