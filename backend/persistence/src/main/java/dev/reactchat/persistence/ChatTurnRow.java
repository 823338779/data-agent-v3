package dev.reactchat.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

/** 映射 chat_turn 表。 */
@Getter
@Setter
@TableName(ChatTurnRow.TABLE_NAME)
public class ChatTurnRow {
    static final String TABLE_NAME = "chat_turn";

    /** H2 生成的轮次顺序号。 */
    @TableId(type = IdType.AUTO)
    private Long sequence;

    /** 所属会话标识。 */
    private UUID sessionId;

    /** 客户端生成的本轮请求标识，用于幂等重试。 */
    private UUID requestId;

    /** 发送给 Agent 的用户消息。 */
    private String question;

    /** Agent 的最终回复。 */
    private String answer;

    /** 按完成顺序保存的工具记录 JSON。 */
    private String toolCalls;
}
