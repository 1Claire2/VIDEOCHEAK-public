package com.videocheak.media;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UploadMapper extends BaseMapper<UploadRow> {
    @Select("select * from video_uploads where owner_id=#{owner} and client_request_id=#{requestId}")
    UploadRow byRequest(@Param("owner") long owner,@Param("requestId") String requestId);
    @Select("select * from video_uploads where id=#{id} and owner_id=#{owner}")
    UploadRow owned(@Param("id") String id,@Param("owner") long owner);
    @Select("select * from video_uploads where id=#{id}") UploadRow byId(@Param("id") String id);
    @Select("select * from video_uploads where object_key=#{key}") UploadRow byObjectKey(@Param("key") String key);
    @Update("update video_uploads set status=#{next},updated_at=now(3),lease_until=#{lease} where id=#{id} and status=#{expected}")
    int move(@Param("id") String id,@Param("expected") String expected,@Param("next") String next,@Param("lease") Instant lease);
    @Update("update video_uploads set status='CANCELLING',failure_code='UPLOAD_EXPIRED',updated_at=now(3),lease_until=null where id=#{id} and status='UPLOADING'")
    int expire(@Param("id") String id);
    @Update("update video_uploads set status=#{next},failure_code=#{reason},updated_at=now(3),lease_until=null where id=#{id} and status=#{expected}")
    int finishState(@Param("id") String id,@Param("expected") String expected,@Param("next") String next,@Param("reason") String reason);
    @Update("""
        UPDATE video_uploads SET status='FAILED',failure_code=#{reason},
          updated_at=UTC_TIMESTAMP(3),lease_until=NULL,
          cleanup_due_at=#{dueAt},cleanup_lease_until=NULL,
          cleanup_token=NULL,
          cleanup_failure_code=NULL
        WHERE id=#{id} AND status=#{expected} AND video_id IS NULL
        """)
    int failWithCleanup(@Param("id") String id,
                        @Param("expected") String expected,
                        @Param("reason") String reason,
                        @Param("dueAt") Instant dueAt);
    @Select("""
        SELECT * FROM video_uploads
        WHERE status='FAILED' AND video_id IS NULL
          AND cleanup_completed_at IS NULL
          AND cleanup_due_at<=UTC_TIMESTAMP(3)
          AND (cleanup_lease_until IS NULL
               OR cleanup_lease_until<UTC_TIMESTAMP(3))
        ORDER BY cleanup_due_at,id LIMIT 20
        """)
    List<UploadRow> cleanupDue();
    @Update("""
        UPDATE video_uploads SET cleanup_lease_until=#{lease},
          cleanup_token=#{token},
          cleanup_attempts=cleanup_attempts+1
        WHERE id=#{id} AND status='FAILED' AND video_id IS NULL
          AND cleanup_completed_at IS NULL
          AND cleanup_due_at<=UTC_TIMESTAMP(3)
          AND (cleanup_lease_until IS NULL
               OR cleanup_lease_until<UTC_TIMESTAMP(3))
        """)
    int claimCleanup(@Param("id") String id, @Param("lease") Instant lease,
                     @Param("token") String token);
    @Update("""
        UPDATE video_uploads SET cleanup_completed_at=UTC_TIMESTAMP(3),
          cleanup_due_at=NULL,cleanup_lease_until=NULL,cleanup_token=NULL,
          cleanup_failure_code=NULL
        WHERE id=#{id} AND cleanup_token=#{token}
          AND status='FAILED' AND video_id IS NULL
          AND cleanup_completed_at IS NULL
        """)
    int finishCleanup(@Param("id") String id,
                      @Param("token") String token);
    @Update("""
        UPDATE video_uploads SET cleanup_due_at=#{nextRun},
          cleanup_lease_until=NULL,cleanup_token=NULL,
          cleanup_failure_code=#{reason}
        WHERE id=#{id} AND cleanup_token=#{token}
          AND status='FAILED' AND video_id IS NULL
          AND cleanup_completed_at IS NULL
        """)
    int retryCleanup(@Param("id") String id,
                     @Param("token") String token,
                     @Param("nextRun") Instant nextRun,
                     @Param("reason") String reason);
    @Update("update video_uploads set status='READY',video_id=#{videoId},failure_code=null,updated_at=now(3),lease_until=null where id=#{id} and status='VERIFYING'")
    int ready(@Param("id") String id,@Param("videoId") long videoId);
    @Select("select * from video_uploads where status in ('COMPLETING','VERIFYING','CANCELLING') and (lease_until is null or lease_until < now(3)) order by updated_at limit 20")
    List<UploadRow> due();
    @Select("select * from video_uploads where status='UPLOADING' and expires_at < now(3) limit 20")
    List<UploadRow> expired();
    @Update("update video_uploads set lease_until=#{lease},attempts=attempts+1 where id=#{id} and status=#{state} and (lease_until is null or lease_until < now(3))")
    int claim(@Param("id") String id,@Param("state") String state,@Param("lease") Instant lease);
    @Update("update video_uploads set lease_until=#{lease},failure_code=#{reason},updated_at=now(3) where id=#{id} and status=#{state}")
    int retryAt(@Param("id") String id,@Param("state") String state,@Param("lease") Instant lease,@Param("reason") String reason);
    @Update("update video_uploads set expires_at=date_add(now(3),interval 24 hour),updated_at=now(3) where id=#{id} and status='UPLOADING'")
    int touch(@Param("id") String id);
}
