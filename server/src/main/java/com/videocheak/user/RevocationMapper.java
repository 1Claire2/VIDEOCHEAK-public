package com.videocheak.user;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface RevocationMapper {
    class Event { public long id; public long userId; public long newAuthVersion; }
    @Insert("INSERT INTO session_revocation_event(user_id,new_auth_version,status,attempts,next_retry_at,created_at) VALUES(#{userId},#{version},'PENDING',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))") int insert(@Param("userId") long userId,@Param("version") long version);
    @Select("SELECT id,user_id AS userId,new_auth_version AS newAuthVersion FROM session_revocation_event WHERE status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3) ORDER BY id LIMIT 20") List<Event> pending();
    @Update("UPDATE session_revocation_event SET status='DONE',completed_at=UTC_TIMESTAMP(3) WHERE id=#{id}") int done(@Param("id") long id);
    @Update("UPDATE session_revocation_event SET attempts=attempts+1,next_retry_at=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 30 SECOND) WHERE id=#{id}") int retry(@Param("id") long id);
}
