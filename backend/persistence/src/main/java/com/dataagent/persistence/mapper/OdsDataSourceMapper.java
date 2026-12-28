package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import java.util.UUID;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface OdsDataSourceMapper extends BaseMapper<OdsDataSourceEntity> {
    // 只有连接身份或库变化才撤销现有会话的访问。
    @Update("""
        UPDATE user_ods_data_source
        SET name=#{row.name}, host=#{row.host}, port=#{row.port}, schema_name=#{row.schemaName},
            username=#{row.username}, password_ciphertext=#{row.passwordCiphertext},
            config_version=config_version+1,
            scope_version=scope_version+CASE WHEN (host,port,schema_name,username)
                = (#{row.host},#{row.port},#{row.schemaName},#{row.username}) THEN 0 ELSE 1 END
        WHERE user_id=#{row.userId} AND id=#{row.id} AND config_version=#{version} AND NOT is_deleted
        """)
    int updateOwned(@Param("row") OdsDataSourceEntity row, @Param("version") long version);

    @Update("""
        UPDATE user_ods_data_source SET password_ciphertext=NULL, is_deleted=true, config_version=config_version+1
        WHERE user_id=#{userId} AND id=#{id} AND config_version=#{version} AND NOT is_deleted
        """)
    int deleteOwned(@Param("userId") UUID userId, @Param("id") UUID id, @Param("version") long version);
}
