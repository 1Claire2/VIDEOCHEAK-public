package com.videocheak.agent;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface AgentReviewMapper {
    @Insert("""
        INSERT INTO agent_reviews(task_id,video_id,video_version,analysis_task_id,
          analysis_version,rule_version,agent_version,model_version,generation,
          execution_attempt,status,coverage_status,candidate_limit,batch_size,started_at)
        VALUES(#{taskId},#{videoId},#{videoVersion},#{analysisTaskId},
          #{analysisVersion},#{ruleVersion},#{agentVersion},#{modelVersion},
          #{generation},#{executionAttempt},'RUNNING',#{coverageStatus},
          #{candidateLimit},#{batchSize},UTC_TIMESTAMP(3))
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int create(AgentReviewRow row);

    @Select("SELECT * FROM agent_reviews WHERE task_id=#{taskId}")
    AgentReviewRow byTask(@Param("taskId") long taskId);

    @Select("SELECT * FROM agent_reviews WHERE id=#{id}")
    AgentReviewRow byId(@Param("id") long id);

    @Update("""
        UPDATE agent_reviews SET generation=#{generation},
          execution_attempt=#{executionAttempt}, status='RUNNING',
          recommendation=NULL, assessment_count=0, failure_code=NULL,
          reason=NULL, unresolved_questions=NULL, unprocessed_ranges=NULL,
          started_at=UTC_TIMESTAMP(3), completed_at=NULL,
          coverage_status=#{coverageStatus}, analysis_task_id=#{analysisTaskId},
          analysis_version=#{analysisVersion}, rule_version=#{ruleVersion},
          agent_version=#{agentVersion}, model_version=#{modelVersion},
          candidate_limit=#{candidateLimit}, batch_size=#{batchSize}
        WHERE id=#{id}
        """)
    int restart(AgentReviewRow row);

    @Update("""
        UPDATE agent_reviews SET status='FAILED', failure_code=#{code},
          completed_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND generation=#{generation}
          AND execution_attempt=#{attempt} AND status='RUNNING'
        """)
    int fail(@Param("id") long id, @Param("generation") int generation,
             @Param("attempt") int attempt, @Param("code") String code);

    @Update("""
        UPDATE agent_reviews SET status='COMPLETED', recommendation=#{recommendation},
          assessment_count=#{assessmentCount}, reason=#{reason},
          unresolved_questions=#{unresolvedQuestions},
          unprocessed_ranges=#{unprocessedRanges}, completed_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND generation=#{generation}
          AND execution_attempt=#{executionAttempt} AND status='RUNNING'
        """)
    int finish(AgentReviewRow row);

    @Delete("DELETE FROM agent_assessments WHERE agent_review_id=#{id}")
    int clearAssessments(@Param("id") long id);

    @Delete("DELETE FROM agent_trace_events WHERE agent_review_id=#{id}")
    int clearTrace(@Param("id") long id);

    @Insert("""
        INSERT INTO agent_assessments(agent_review_id,candidate_id,start_ms,end_ms,
          context_start_ms,context_end_ms,recommendation,rule_ids,evidence_ids,
          counter_evidence_ids,unresolved_questions,coverage_limitations,
          reason,exception_considered)
        VALUES(#{agentReviewId},#{candidateId},#{startMs},#{endMs},
          #{contextStartMs},#{contextEndMs},#{recommendation},#{ruleIds},
          #{evidenceIds},#{counterEvidenceIds},#{unresolvedQuestions},
          #{coverageLimitations},#{reason},#{exceptionConsidered})
        """)
    int addAssessment(AgentAssessmentRow row);

    @Update("""
        UPDATE agent_reviews SET assessment_count=#{count}
        WHERE id=#{id} AND generation=#{generation}
          AND execution_attempt=#{attempt} AND status='RUNNING'
        """)
    int updateProgress(@Param("id") long id,
                       @Param("generation") int generation,
                       @Param("attempt") int attempt,
                       @Param("count") long count);

    @Select("""
        SELECT * FROM agent_assessments WHERE agent_review_id=#{id}
          AND (#{recommendation} IS NULL OR recommendation=#{recommendation})
        ORDER BY start_ms,id LIMIT #{size} OFFSET #{offset}
        """)
    List<AgentAssessmentRow> assessments(@Param("id") long id,
            @Param("recommendation") String recommendation,
            @Param("offset") int offset, @Param("size") int size);

    @Select("""
        SELECT COUNT(*) FROM agent_assessments WHERE agent_review_id=#{id}
          AND (#{recommendation} IS NULL OR recommendation=#{recommendation})
        """)
    long assessmentCount(@Param("id") long id,
                         @Param("recommendation") String recommendation);

    @Select("""
        SELECT * FROM agent_assessments WHERE agent_review_id=#{id}
          AND candidate_id=#{candidateId}
        """)
    AgentAssessmentRow assessment(@Param("id") long id,
                                  @Param("candidateId") long candidateId);

    @Select("""
        SELECT * FROM agent_assessments WHERE agent_review_id=#{id}
        ORDER BY start_ms,id
        """)
    List<AgentAssessmentRow> allAssessments(@Param("id") long id);

    @Insert("""
        INSERT INTO agent_trace_events(agent_review_id,step,kind,tool_name,
          duration_ms,input_tokens,output_tokens,status,error_code)
        VALUES(#{agentReviewId},#{step},#{kind},#{toolName},#{durationMs},
          #{inputTokens},#{outputTokens},#{status},#{errorCode})
        """)
    int addTrace(AgentTraceRow row);

    @Select("""
        SELECT * FROM agent_trace_events WHERE agent_review_id=#{id}
        ORDER BY step,id LIMIT #{size} OFFSET #{offset}
        """)
    List<AgentTraceRow> trace(@Param("id") long id,
            @Param("offset") int offset, @Param("size") int size);

    @Select("SELECT COUNT(*) FROM agent_trace_events WHERE agent_review_id=#{id}")
    long traceCount(@Param("id") long id);

    @Insert("""
        INSERT INTO agent_rescans(agent_review_id,candidate_id,generation,
          execution_attempt,start_ms,end_ms,reason,coverage_json,
          context_json,hits_json,snapshot_keys_json)
        VALUES(#{agentReviewId},#{candidateId},#{generation},
          #{executionAttempt},#{startMs},#{endMs},#{reason},#{coverageJson},
          #{contextJson},#{hitsJson},#{snapshotKeysJson})
        """)
    int addRescan(AgentRescanRow row);

    @Select("""
        SELECT * FROM agent_rescans WHERE agent_review_id=#{id}
          AND candidate_id=#{candidateId} AND generation=#{generation}
          AND execution_attempt=#{attempt} ORDER BY id
        """)
    List<AgentRescanRow> rescans(@Param("id") long id,
            @Param("candidateId") long candidateId,
            @Param("generation") int generation,
            @Param("attempt") int attempt);

    @Select("""
        SELECT * FROM agent_rescans WHERE id=#{rescanId}
          AND agent_review_id=#{id} AND generation=#{generation}
          AND execution_attempt=#{attempt}
        """)
    AgentRescanRow rescan(@Param("id") long id,
            @Param("rescanId") long rescanId,
            @Param("generation") int generation,
            @Param("attempt") int attempt);

    @Select("""
        SELECT r.id,r.snapshot_keys_json FROM agent_rescans r
        JOIN agent_reviews a ON a.id=r.agent_review_id
        JOIN videos v ON v.id=a.video_id
        WHERE JSON_LENGTH(r.snapshot_keys_json)>0
          AND (v.status='DELETED' OR r.created_at<DATE_SUB(UTC_TIMESTAMP(3),
               INTERVAL #{days} DAY))
        ORDER BY r.id LIMIT 100
        """)
    List<AgentRescanRow> expiredRescans(@Param("days") int days);

    @Update("""
        UPDATE agent_rescans SET snapshot_keys_json='[]'
        WHERE id=#{id} AND snapshot_keys_json=#{keys}
        """)
    int clearRescanImages(@Param("id") long id,
                          @Param("keys") String keys);
}
