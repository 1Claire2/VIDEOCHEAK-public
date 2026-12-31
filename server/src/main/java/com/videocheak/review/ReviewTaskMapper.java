package com.videocheak.review;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReviewTaskMapper extends BaseMapper<ReviewTaskRow> {
    @Select("SELECT * FROM review_tasks WHERE video_id=#{videoId} ORDER BY review_round DESC LIMIT 1")
    ReviewTaskRow byVideo(@Param("videoId") long videoId);

    @Select("SELECT * FROM review_tasks WHERE id=#{id}")
    ReviewTaskRow byId(@Param("id") long id);

    @Select("""
        SELECT t.* FROM review_tasks t JOIN videos v ON v.id=t.video_id
        WHERE v.status <> 'DELETED'
          AND (#{status} IS NULL OR t.status=#{status})
          AND (#{videoId} IS NULL OR t.video_id=#{videoId})
        ORDER BY t.id DESC LIMIT #{size} OFFSET #{offset}
        """)
    List<ReviewTaskRow> page(@Param("status") String status, @Param("videoId") Long videoId,
                             @Param("offset") int offset, @Param("size") int size);

    @Select("""
        SELECT COUNT(*) FROM review_tasks t JOIN videos v ON v.id=t.video_id
        WHERE v.status <> 'DELETED'
          AND (#{status} IS NULL OR t.status=#{status})
          AND (#{videoId} IS NULL OR t.video_id=#{videoId})
        """)
    long count(@Param("status") String status, @Param("videoId") Long videoId);

    @Update("""
        UPDATE review_tasks SET status='RUNNING', attempts=attempts+1,
          execution_token=#{token}, lease_until=#{lease}, failure_code=NULL,
          version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='QUEUED' AND generation=#{generation}
          AND attempts=#{expectedAttempts}
          AND (SELECT status FROM videos WHERE id=video_id)='PENDING_REVIEW'
          AND (SELECT version FROM videos WHERE id=video_id)=video_version
        """)
    int claim(@Param("id") long id, @Param("generation") int generation,
              @Param("expectedAttempts") int expectedAttempts,
              @Param("token") String token, @Param("lease") Instant lease);

    @Update("""
        UPDATE review_tasks SET lease_until=#{lease}, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND execution_token=#{token}
        """)
    int renew(@Param("id") long id, @Param("token") String token, @Param("lease") Instant lease);

    @Update("""
        UPDATE review_tasks SET status='SUCCEEDED', execution_token=NULL, lease_until=NULL,
          version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND execution_token=#{token}
          AND (SELECT status FROM videos WHERE id=video_id)='PENDING_REVIEW'
          AND (SELECT version FROM videos WHERE id=video_id)=video_version
        """)
    int succeed(@Param("id") long id, @Param("token") String token);

    @Update("""
        UPDATE review_tasks SET status='QUEUED', current_stage='AD_EVIDENCE',
          attempts=0, generation=generation+1, execution_token=NULL,
          lease_until=NULL, version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND current_stage='MEDIA_CHECK'
          AND execution_token=#{token}
          AND (SELECT status FROM videos WHERE id=video_id)='PENDING_REVIEW'
          AND (SELECT version FROM videos WHERE id=video_id)=video_version
        """)
    int advanceToEvidence(@Param("id") long id, @Param("token") String token);

    @Update("""
        UPDATE review_tasks SET status='QUEUED', current_stage='AGENT_REVIEW',
          attempts=0, generation=generation+1, execution_token=NULL,
          lease_until=NULL, version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND current_stage='AD_EVIDENCE'
          AND execution_token=#{token}
          AND (SELECT status FROM videos WHERE id=video_id)='PENDING_REVIEW'
          AND (SELECT version FROM videos WHERE id=video_id)=video_version
        """)
    int advanceToAgent(@Param("id") long id, @Param("token") String token);

    @Update("""
        UPDATE review_tasks SET status=#{status}, failure_code=#{failure},
          next_run_at=#{nextRun}, execution_token=NULL, lease_until=NULL,
          version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND execution_token=#{token}
        """)
    int fail(@Param("id") long id, @Param("token") String token,
             @Param("status") String status, @Param("failure") String failure,
             @Param("nextRun") Instant nextRun);

    @Update("""
        UPDATE review_tasks SET status=#{status}, failure_code=#{failure},
          next_run_at=#{nextRun}, execution_token=NULL, lease_until=NULL,
          version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='RUNNING' AND execution_token=#{token}
          AND lease_until<UTC_TIMESTAMP(3)
        """)
    int failExpired(@Param("id") long id, @Param("token") String token,
                    @Param("status") String status,
                    @Param("failure") String failure,
                    @Param("nextRun") Instant nextRun);

    @Select("SELECT * FROM review_tasks WHERE status='RETRY_WAIT' AND next_run_at<=UTC_TIMESTAMP(3) ORDER BY next_run_at LIMIT 20")
    List<ReviewTaskRow> dueRetries();

    @Select("SELECT * FROM review_tasks WHERE status='RUNNING' AND lease_until<UTC_TIMESTAMP(3) ORDER BY lease_until LIMIT 20")
    List<ReviewTaskRow> expiredLeases();

    @Select("SELECT * FROM review_tasks WHERE id=#{id} AND status='RUNNING' "
            + "AND lease_until<UTC_TIMESTAMP(3)")
    ReviewTaskRow expiredLease(@Param("id") long id);

    @Select("""
        SELECT t.* FROM review_tasks t JOIN videos v ON v.id=t.video_id
        WHERE (v.status IN ('DELETING','DELETED') OR v.version<>t.video_version)
          AND t.status NOT IN ('CANCELLED','FAILED')
        ORDER BY t.id LIMIT 20
        """)
    List<ReviewTaskRow> deletedVideos();

    @Update("""
        UPDATE review_tasks SET status='QUEUED', next_run_at=NULL, execution_token=NULL,
          lease_until=NULL, failure_code=NULL, version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status=#{expected} AND generation=#{generation}
        """)
    int requeue(@Param("id") long id, @Param("expected") String expected,
                @Param("generation") int generation);

    @Update("""
        UPDATE review_tasks SET status='CANCELLED', execution_token=NULL, lease_until=NULL,
          failure_code='VIDEO_DELETED', version=version+1, updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status NOT IN ('CANCELLED','FAILED')
        """)
    int cancel(@Param("id") long id);

    @Update("""
        UPDATE review_tasks SET status='QUEUED', attempts=0, generation=generation+1,
          failure_code=NULL, next_run_at=NULL, version=version+1,
          updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='FAILED' AND version=#{version}
        """)
    int manualRetry(@Param("id") long id, @Param("version") int version);
}
