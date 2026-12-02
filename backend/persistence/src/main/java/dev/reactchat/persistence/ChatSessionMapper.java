package dev.reactchat.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 提供 chat_session 表的 MyBatis-Plus 操作。 */
@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSessionRow> {
}
