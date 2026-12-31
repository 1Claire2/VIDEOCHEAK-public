package com.videocheak.review;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReviewStageMapper {
    @Insert("""
        INSERT INTO review_task_stages(task_id,name,status)
        VALUES(#{taskId},'MEDIA_CHECK','QUEUED')
        """)
    int add(@Param("taskId") long taskId);

    @Insert("""
        INSERT INTO review_task_stages(task_id,name,status)
        VALUES(#{taskId},'AD_EVIDENCE','QUEUED')
        """)
    int addEvidence(@Param("taskId") long taskId);

    @Insert("""
        INSERT INTO review_task_stages(task_id,name,status)
        VALUES(#{taskId},'AGENT_REVIEW','QUEUED')
        """)
    int addAgent(@Param("taskId") long taskId);

    @Select("""
        SELECT COUNT(*) FROM review_task_stages
        WHERE task_id=#{taskId} AND name='MEDIA_CHECK' AND status='SUCCEEDED'
        """)
    int mediaSucceeded(@Param("taskId") long taskId);

    @Select("""
        SELECT name,status,attempts,started_at AS startedAt,
          finished_at AS finishedAt,failure_code AS failureCode
        FROM review_task_stages WHERE task_id=#{taskId} ORDER BY id
        """)
    List<Map<String, Object>> list(@Param("taskId") long taskId);

    @Update("""
        UPDATE review_task_stages SET status='RUNNING', attempts=attempts+1,
          started_at=UTC_TIMESTAMP(3), finished_at=NULL, failure_code=NULL
        WHERE task_id=#{taskId} AND name=#{name}
        """)
    int running(@Param("taskId") long taskId, @Param("name") String name);

    @Update("""
        UPDATE review_task_stages SET status=#{status}, failure_code=#{failure},
          finished_at=UTC_TIMESTAMP(3)
        WHERE task_id=#{taskId} AND name=#{name}
        """)
    int finish(@Param("taskId") long taskId, @Param("name") String name,
               @Param("status") String status,
               @Param("failure") String failure);

    @Update("""
        UPDATE review_task_stages SET status='QUEUED', failure_code=NULL,
          started_at=NULL, finished_at=NULL
        WHERE task_id=#{taskId} AND name=#{name}
        """)
    int requeue(@Param("taskId") long taskId, @Param("name") String name);
}
