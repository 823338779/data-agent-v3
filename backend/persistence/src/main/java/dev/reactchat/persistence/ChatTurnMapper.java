package dev.reactchat.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 提供 chat_turn 表的 MyBatis-Plus 操作。 */
@Mapper
public interface ChatTurnMapper extends BaseMapper<ChatTurnRow> {
}
