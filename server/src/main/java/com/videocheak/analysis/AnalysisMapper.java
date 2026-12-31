package com.videocheak.analysis;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface AnalysisMapper {
    @Select("SELECT * FROM analysis_tasks WHERE task_id=#{taskId} AND video_version=#{version} AND analysis_version=#{analysisVersion}")
    AnalysisTaskRow byReviewTask(@Param("taskId") long taskId,
                                 @Param("version") int version,
                                 @Param("analysisVersion") String analysisVersion);

    @Select("SELECT * FROM analysis_tasks WHERE task_id=#{taskId} AND video_version=#{version} ORDER BY id DESC LIMIT 1")
    AnalysisTaskRow latestByTask(@Param("taskId") long taskId,
                                 @Param("version") int version);

    @Select("SELECT * FROM analysis_tasks WHERE id=#{id}")
    AnalysisTaskRow byId(@Param("id") long id);

    @Insert("""
        INSERT INTO analysis_tasks(task_id,video_id,video_version,generation,
          execution_attempt,analysis_version,
          status,created_at,started_at)
        VALUES(#{taskId},#{videoId},#{videoVersion},#{generation},
          #{executionAttempt},#{analysisVersion},
          'RUNNING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int create(AnalysisTaskRow row);

    @Update("""
        UPDATE analysis_tasks SET status='RUNNING', generation=#{generation},
          execution_attempt=#{attempt},
          started_at=UTC_TIMESTAMP(3), completed_at=NULL, failure_code=NULL,
          context_status='NOT_AVAILABLE'
        WHERE id=#{id} AND (generation<#{generation}
          OR (generation=#{generation} AND execution_attempt<#{attempt}))
        """)
    int restart(@Param("id") long id, @Param("generation") int generation,
                @Param("attempt") int attempt);

    @Update("""
        UPDATE analysis_tasks SET status=#{status}, candidate_count=#{candidateCount},
          coverage_status=#{coverageStatus}, failure_code=#{failureCode},
          completed_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND generation=#{generation}
          AND execution_attempt=#{attempt}
        """)
    int finish(@Param("id") long id, @Param("generation") int generation,
               @Param("attempt") int attempt,
               @Param("status") String status,
               @Param("candidateCount") int candidateCount,
               @Param("coverageStatus") String coverageStatus,
               @Param("failureCode") String failureCode);

    @Delete("DELETE FROM analysis_candidate_evidence WHERE candidate_id IN (SELECT id FROM analysis_candidates WHERE analysis_task_id=#{id})")
    int clearLinks(@Param("id") long id);

    @Delete("DELETE FROM analysis_candidates WHERE analysis_task_id=#{id}")
    int clearCandidates(@Param("id") long id);

    @Delete("DELETE FROM analysis_evidence WHERE analysis_task_id=#{id}")
    int clearEvidence(@Param("id") long id);

    @Select("SELECT object_key FROM analysis_evidence WHERE analysis_task_id=#{id} AND object_key IS NOT NULL")
    List<String> evidenceKeys(@Param("id") long id);

    @Delete("DELETE FROM analysis_coverage WHERE analysis_task_id=#{id}")
    int clearCoverage(@Param("id") long id);

    @Delete("DELETE FROM analysis_context WHERE analysis_task_id=#{id}")
    int clearContext(@Param("id") long id);

    @Insert("""
        INSERT INTO analysis_context(analysis_task_id,source,start_ms,end_ms,
          raw_text,normalized_text,box_x,box_y,box_width,box_height,
          recognition_confidence,model_version)
        VALUES(#{analysisTaskId},#{source},#{startMs},#{endMs},
          #{rawText},#{normalizedText},#{boxX},#{boxY},#{boxWidth},#{boxHeight},
          #{recognitionConfidence},#{modelVersion})
        """)
    int addContext(ContextRow row);

    @Select("""
        SELECT * FROM analysis_context WHERE analysis_task_id=#{id}
          AND end_ms>#{start} AND start_ms<#{end}
        ORDER BY start_ms,id LIMIT #{limit}
        """)
    List<ContextRow> context(@Param("id") long id,
                             @Param("start") long start,
                             @Param("end") long end,
                             @Param("limit") int limit);

    @Update("UPDATE analysis_tasks SET context_status=#{status} WHERE id=#{id}")
    int contextStatus(@Param("id") long id,
                      @Param("status") String status);

    @Insert("""
        INSERT INTO analysis_evidence(analysis_task_id,source,start_ms,end_ms,raw_text,
          normalized_text,box_x,box_y,box_width,box_height,object_key,
          recognition_confidence,model_version)
        VALUES(#{analysisTaskId},#{source},#{startMs},#{endMs},#{rawText},
          #{normalizedText},#{boxX},#{boxY},#{boxWidth},#{boxHeight},#{objectKey},
          #{recognitionConfidence},#{modelVersion})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addEvidence(EvidenceRow row);

    @Insert("""
        INSERT INTO analysis_candidates(analysis_task_id,types,start_ms,end_ms,
          occurrences,context_start_ms,context_end_ms)
        VALUES(#{analysisTaskId},#{types},#{startMs},#{endMs},
          #{occurrences},#{contextStartMs},#{contextEndMs})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addCandidate(CandidateRow row);

    @Insert("INSERT INTO analysis_candidate_evidence(candidate_id,evidence_id) VALUES(#{candidateId},#{evidenceId})")
    int link(@Param("candidateId") long candidateId,
             @Param("evidenceId") long evidenceId);

    @Insert("""
        INSERT INTO analysis_coverage(analysis_task_id,start_ms,end_ms,visual_status,
          audio_status,code_status,failure_code)
        VALUES(#{analysisTaskId},#{startMs},#{endMs},#{visualStatus},
          #{audioStatus},#{codeStatus},#{failureCode})
        """)
    int addCoverage(CoverageRow row);

    @Select("SELECT * FROM analysis_coverage WHERE analysis_task_id=#{id} ORDER BY start_ms")
    List<CoverageRow> coverage(@Param("id") long id);

    @Select("""
        SELECT * FROM analysis_candidates WHERE analysis_task_id=#{id}
          AND (#{type} IS NULL OR FIND_IN_SET(#{type},types)>0)
        ORDER BY start_ms,id LIMIT #{size} OFFSET #{offset}
        """)
    List<CandidateRow> candidates(@Param("id") long id, @Param("type") String type,
                                  @Param("offset") int offset, @Param("size") int size);

    @Select("SELECT COUNT(*) FROM analysis_candidates WHERE analysis_task_id=#{id} AND (#{type} IS NULL OR FIND_IN_SET(#{type},types)>0)")
    long candidateCount(@Param("id") long id, @Param("type") String type);

    @Select("SELECT * FROM analysis_candidates WHERE id=#{id} AND analysis_task_id=#{taskId}")
    CandidateRow candidate(@Param("taskId") long taskId, @Param("id") long id);

    @Select("""
        SELECT e.* FROM analysis_evidence e JOIN analysis_candidate_evidence l
          ON l.evidence_id=e.id WHERE l.candidate_id=#{candidateId}
        ORDER BY e.start_ms,e.id
        """)
    List<EvidenceRow> candidateEvidence(@Param("candidateId") long candidateId);

    @Select("SELECT * FROM analysis_evidence WHERE id=#{id} AND analysis_task_id=#{taskId}")
    EvidenceRow evidence(@Param("taskId") long taskId, @Param("id") long id);

    @Select("""
        SELECT e.id,e.object_key FROM analysis_evidence e
        JOIN analysis_tasks a ON a.id=e.analysis_task_id
        JOIN videos v ON v.id=a.video_id
        WHERE e.object_key IS NOT NULL
          AND (v.status='DELETED' OR a.completed_at<DATE_SUB(UTC_TIMESTAMP(3),
               INTERVAL #{days} DAY))
        ORDER BY e.id LIMIT 100
        """)
    List<EvidenceRow> expiredArtifacts(@Param("days") int days);

    @Update("UPDATE analysis_evidence SET object_key=NULL WHERE id=#{id} AND object_key=#{key}")
    int clearArtifact(@Param("id") long id, @Param("key") String key);
}
