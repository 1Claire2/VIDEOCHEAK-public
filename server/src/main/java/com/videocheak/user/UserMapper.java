package com.videocheak.user;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface UserMapper extends BaseMapper<UserEntity> {
    @Select("SELECT * FROM sys_user WHERE id=#{id} FOR UPDATE") UserEntity lock(@Param("id") long id);
    @Update("UPDATE sys_user SET display_name=#{name},version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND version=#{version}") int updateName(@Param("id") long id,@Param("version") int version,@Param("name") String name);
    @Update("UPDATE sys_user SET password_hash=#{hash},must_change_password=false,version=version+1,auth_version=auth_version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND version=#{version}") int changePassword(@Param("id") long id,@Param("version") int version,@Param("hash") String hash);
    @Update("UPDATE sys_user SET role=#{role},version=version+1,auth_version=auth_version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND version=#{version}") int updateRole(@Param("id") long id,@Param("version") int version,@Param("role") String role);
    @Update("UPDATE sys_user SET status=#{status},version=version+1,auth_version=auth_version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND version=#{version}") int updateStatus(@Param("id") long id,@Param("version") int version,@Param("status") String status);
    @Update("UPDATE sys_user SET last_login_at=UTC_TIMESTAMP(3) WHERE id=#{id}") int lastLogin(@Param("id") long id);
    @Update("UPDATE sys_user SET version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=#{id}") int incrementVersion(@Param("id") long id);
    @Select("<script>SELECT * FROM sys_user <where><if test='username != null'>AND username=#{username}</if><if test='role != null'>AND role=#{role}</if><if test='status != null'>AND status=#{status}</if></where> ORDER BY created_at DESC,id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<UserEntity> page(@Param("offset") int offset,@Param("limit") int limit,@Param("username") String username,@Param("role") String role,@Param("status") String status);
    @Select("<script>SELECT COUNT(*) FROM sys_user <where><if test='username != null'>AND username=#{username}</if><if test='role != null'>AND role=#{role}</if><if test='status != null'>AND status=#{status}</if></where></script>")
    long countFiltered(@Param("username") String username,@Param("role") String role,@Param("status") String status);
}
