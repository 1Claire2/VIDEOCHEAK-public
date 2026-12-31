package com.videocheak.review;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReviewEventMapper {
    @Select("""
        SELECT id,event_key,event_type,video_id,task_id,generation,expected_attempts,
          status,attempts,available_at,lease_until
        FROM media_events
        WHERE (status='PENDING' AND COALESCE(available_at,created_at)<=UTC_TIMESTAMP(3))
           OR (status='SENDING' AND lease_until<UTC_TIMESTAMP(3))
        ORDER BY id LIMIT 20
        """)
    List<ReviewEventRow> due();

    @Update("""
        UPDATE media_events SET status='SENDING', lease_until=#{lease}, attempts=attempts+1
        WHERE id=#{id} AND
          ((status='PENDING' AND COALESCE(available_at,created_at)<=UTC_TIMESTAMP(3))
           OR (status='SENDING' AND lease_until<UTC_TIMESTAMP(3)))
        """)
    int claim(@Param("id") long id, @Param("lease") Instant lease);

    @Update("""
        UPDATE media_events SET status='SENT', lease_until=NULL, published_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='SENDING'
        """)
    int sent(@Param("id") long id);

    @Update("""
        UPDATE media_events SET status='PENDING', lease_until=NULL, available_at=#{next}
        WHERE id=#{id} AND status='SENDING'
        """)
    int defer(@Param("id") long id, @Param("next") Instant next);

    @Insert("""
        INSERT INTO media_events(event_key,event_type,video_id,task_id,generation,
          expected_attempts,status,available_at,created_at)
        VALUES(#{key},#{type},#{videoId},#{taskId},#{generation},#{expectedAttempts},
          'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
        """)
    int add(@Param("key") String key, @Param("type") String type,
            @Param("videoId") long videoId, @Param("taskId") long taskId,
            @Param("generation") int generation,
            @Param("expectedAttempts") int expectedAttempts);
}
