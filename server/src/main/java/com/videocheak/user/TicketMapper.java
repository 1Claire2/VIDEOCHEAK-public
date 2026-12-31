package com.videocheak.user;

import org.apache.ibatis.annotations.*;

@Mapper
public interface TicketMapper {
    class TicketRow { public long id; public long userId; }
    @Select("SELECT id,user_id AS userId FROM password_reset_ticket WHERE token_hash=#{hash}") TicketRow byHash(@Param("hash") byte[] hash);
    @Select("SELECT id,user_id AS userId FROM password_reset_ticket WHERE id=#{id} AND consumed_at IS NULL AND revoked_at IS NULL AND expires_at>UTC_TIMESTAMP(3) FOR UPDATE") TicketRow activeLocked(@Param("id") long id);
    @Insert("INSERT INTO password_reset_ticket(user_id,token_hash,issued_by,created_at,expires_at) VALUES(#{userId},#{hash},#{issuedBy},UTC_TIMESTAMP(3),DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 30 MINUTE))") int issue(@Param("userId") long userId,@Param("hash") byte[] hash,@Param("issuedBy") long issuedBy);
    @Update("UPDATE password_reset_ticket SET revoked_at=UTC_TIMESTAMP(3) WHERE user_id=#{userId} AND consumed_at IS NULL AND revoked_at IS NULL") int revokeAll(@Param("userId") long userId);
    @Update("UPDATE password_reset_ticket SET revoked_at=UTC_TIMESTAMP(3) WHERE user_id=#{userId} AND id != #{exceptId} AND consumed_at IS NULL AND revoked_at IS NULL") int revokeExcept(@Param("userId") long userId,@Param("exceptId") long exceptId);
    @Update("UPDATE password_reset_ticket SET consumed_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND consumed_at IS NULL") int consume(@Param("id") long id);
}
