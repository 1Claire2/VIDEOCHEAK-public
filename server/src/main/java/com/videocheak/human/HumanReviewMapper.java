package com.videocheak.human;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface HumanReviewMapper {
    @Insert("""
        INSERT IGNORE INTO human_review_cases(task_id,video_id,video_version,
          review_round,rule_version,status)
        VALUES(#{taskId},#{videoId},#{videoVersion},#{reviewRound},
          #{ruleVersion},'INITIAL_PENDING')
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addCase(HumanCaseRow row);

    @Select("SELECT * FROM human_review_cases WHERE task_id=#{taskId}")
    HumanCaseRow byTask(@Param("taskId") long taskId);

    @Select("SELECT * FROM human_review_cases WHERE id=#{id}")
    HumanCaseRow byId(@Param("id") long id);

    @Select("SELECT * FROM human_review_cases WHERE id=#{id} FOR UPDATE")
    HumanCaseRow lockCase(@Param("id") long id);

    @Select("""
        SELECT * FROM human_review_cases WHERE video_id=#{videoId}
        ORDER BY review_round DESC LIMIT 1
        """)
    HumanCaseRow byVideo(@Param("videoId") long videoId);

    @Select("""
        SELECT c.* FROM human_review_cases c JOIN videos v ON v.id=c.video_id
        WHERE v.status='PENDING_REVIEW' AND v.version=c.video_version
          AND ((#{queue}='INITIAL' AND c.status IN
            ('INITIAL_PENDING','INITIAL_IN_PROGRESS'))
            OR (#{queue}='ARBITRATION' AND c.status IN
            ('ARBITRATION_PENDING','ARBITRATION_IN_PROGRESS')))
          AND EXISTS (SELECT 1 FROM human_review_assignments a
            WHERE a.case_id=c.id
              AND (a.status='AVAILABLE' OR
                (a.status='CLAIMED' AND a.lease_until<UTC_TIMESTAMP(3))))
          AND NOT EXISTS (SELECT 1 FROM human_review_votes x
            WHERE x.case_id=c.id AND x.reviewer_id=#{reviewer})
          AND NOT EXISTS (SELECT 1 FROM human_review_assignments y
            WHERE y.case_id=c.id AND y.reviewer_id=#{reviewer}
              AND y.status='CLAIMED' AND y.lease_until>=UTC_TIMESTAMP(3))
        ORDER BY c.created_at,c.id LIMIT #{size} OFFSET #{offset}
        """)
    List<HumanCaseRow> queue(@Param("queue") String queue,
            @Param("reviewer") long reviewer,
            @Param("offset") int offset, @Param("size") int size);

    @Select("""
        SELECT COUNT(*) FROM human_review_cases c JOIN videos v ON v.id=c.video_id
        WHERE v.status='PENDING_REVIEW' AND v.version=c.video_version
          AND ((#{queue}='INITIAL' AND c.status IN
            ('INITIAL_PENDING','INITIAL_IN_PROGRESS'))
            OR (#{queue}='ARBITRATION' AND c.status IN
            ('ARBITRATION_PENDING','ARBITRATION_IN_PROGRESS')))
          AND EXISTS (SELECT 1 FROM human_review_assignments a
            WHERE a.case_id=c.id
              AND (a.status='AVAILABLE' OR
                (a.status='CLAIMED' AND a.lease_until<UTC_TIMESTAMP(3))))
          AND NOT EXISTS (SELECT 1 FROM human_review_votes x
            WHERE x.case_id=c.id AND x.reviewer_id=#{reviewer})
          AND NOT EXISTS (SELECT 1 FROM human_review_assignments y
            WHERE y.case_id=c.id AND y.reviewer_id=#{reviewer}
              AND y.status='CLAIMED' AND y.lease_until>=UTC_TIMESTAMP(3))
        """)
    long queueCount(@Param("queue") String queue,
                    @Param("reviewer") long reviewer);

    @Insert("""
        INSERT INTO human_review_assignments(case_id,slot,status)
        VALUES(#{caseId},#{slot},'AVAILABLE')
        """)
    int addSlot(@Param("caseId") long caseId, @Param("slot") int slot);

    @Select("""
        SELECT * FROM human_review_assignments WHERE case_id=#{caseId}
        ORDER BY slot
        """)
    List<HumanAssignmentRow> slots(@Param("caseId") long caseId);

    @Select("SELECT * FROM human_review_assignments WHERE id=#{id}")
    HumanAssignmentRow assignment(@Param("id") long id);

    @Select("SELECT * FROM human_review_assignments WHERE id=#{id} FOR UPDATE")
    HumanAssignmentRow lockAssignment(@Param("id") long id);

    @Select("""
        SELECT * FROM human_review_assignments WHERE case_id=#{caseId}
          AND reviewer_id=#{reviewer} AND status='CLAIMED'
          AND lease_until>=UTC_TIMESTAMP(3) LIMIT 1
        """)
    HumanAssignmentRow activeAssignment(@Param("caseId") long caseId,
                                         @Param("reviewer") long reviewer);

    @Select("""
        SELECT a.* FROM human_review_assignments a
          JOIN human_review_cases c ON c.id=a.case_id
        WHERE a.reviewer_id=#{reviewer} AND a.status=#{status}
        ORDER BY a.id DESC LIMIT #{size} OFFSET #{offset}
        """)
    List<HumanAssignmentRow> mine(@Param("reviewer") long reviewer,
            @Param("status") String status,
            @Param("offset") int offset, @Param("size") int size);

    @Select("""
        SELECT COUNT(*) FROM human_review_assignments
        WHERE reviewer_id=#{reviewer} AND status=#{status}
        """)
    long mineCount(@Param("reviewer") long reviewer,
                   @Param("status") String status);

    @Update("""
        UPDATE human_review_assignments SET reviewer_id=#{reviewer},
          status='CLAIMED',claimed_at=UTC_TIMESTAMP(3),lease_until=#{lease},
          submitted_at=NULL,version=version+1
        WHERE id=#{id} AND (status='AVAILABLE' OR
          (status='CLAIMED' AND lease_until<UTC_TIMESTAMP(3)))
        """)
    int claimSlot(@Param("id") long id, @Param("reviewer") long reviewer,
                  @Param("lease") Instant lease);

    @Update("""
        UPDATE human_review_assignments SET lease_until=#{lease},version=version+1
        WHERE id=#{id} AND reviewer_id=#{reviewer} AND status='CLAIMED'
          AND version=#{version} AND lease_until>=UTC_TIMESTAMP(3)
        """)
    int renew(@Param("id") long id, @Param("reviewer") long reviewer,
              @Param("version") int version, @Param("lease") Instant lease);

    @Update("""
        UPDATE human_review_assignments SET status='SUBMITTED',
          lease_until=NULL,submitted_at=UTC_TIMESTAMP(3),version=version+1
        WHERE id=#{id} AND reviewer_id=#{reviewer} AND status='CLAIMED'
          AND version=#{version} AND lease_until>=UTC_TIMESTAMP(3)
        """)
    int submitSlot(@Param("id") long id, @Param("reviewer") long reviewer,
                   @Param("version") int version);

    @Insert("""
        INSERT INTO human_review_votes(case_id,assignment_id,slot,reviewer_id,
          decision,checked_categories,reason_code,reason,evidence)
        VALUES(#{caseId},#{assignmentId},#{slot},#{reviewerId},#{decision},
          #{checkedCategories},#{reasonCode},#{reason},#{evidence})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addVote(HumanVoteRow row);

    @Select("""
        SELECT * FROM human_review_votes WHERE case_id=#{caseId}
        ORDER BY slot
        """)
    List<HumanVoteRow> votes(@Param("caseId") long caseId);

    @Select("SELECT * FROM human_review_votes WHERE case_id=#{caseId} ORDER BY slot FOR UPDATE")
    List<HumanVoteRow> votesForDecision(@Param("caseId") long caseId);

    @Select("""
        SELECT * FROM human_review_votes WHERE case_id=#{caseId}
          AND reviewer_id=#{reviewer} LIMIT 1
        """)
    HumanVoteRow voteByReviewer(@Param("caseId") long caseId,
                                 @Param("reviewer") long reviewer);

    @Update("""
        UPDATE human_review_cases SET status=#{status},version=version+1,
          updated_at=UTC_TIMESTAMP(3) WHERE id=#{id} AND status=#{expected}
        """)
    int changeStatus(@Param("id") long id,
            @Param("expected") String expected,
            @Param("status") String status);

    @Update("""
        UPDATE human_review_cases SET status=#{status},decision_id=#{decisionId},
          version=version+1,updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status=#{expected} AND decision_id IS NULL
        """)
    int finishCase(@Param("id") long id,
            @Param("expected") String expected,
            @Param("status") String status,
            @Param("decisionId") long decisionId);

    @Insert("""
        INSERT INTO human_review_decisions(case_id,video_id,video_version,
          decision,decided_by,vote_ids,public_reason_code,public_reason,
          published_at)
        VALUES(#{caseId},#{videoId},#{videoVersion},#{decision},#{decidedBy},
          #{voteIds},#{publicReasonCode},#{publicReason},#{publishedAt})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addDecision(HumanDecisionRow row);

    @Select("SELECT * FROM human_review_decisions WHERE case_id=#{caseId}")
    HumanDecisionRow decision(@Param("caseId") long caseId);

    @Insert("""
        INSERT INTO human_review_actions(case_id,assignment_id,actor_id,action)
        VALUES(#{caseId},#{assignmentId},#{actorId},#{action})
        """)
    int addAction(@Param("caseId") long caseId,
            @Param("assignmentId") Long assignmentId,
            @Param("actorId") Long actorId,
            @Param("action") String action);

    @Insert("""
        INSERT IGNORE INTO human_review_requests(actor_id,request_id,operation,
          payload_hash) VALUES(#{actor},#{requestId},#{operation},#{hash})
        """)
    int beginRequest(@Param("actor") long actor,
            @Param("requestId") String requestId,
            @Param("operation") String operation,
            @Param("hash") String hash);

    @Select("""
        SELECT * FROM human_review_requests WHERE actor_id=#{actor}
          AND request_id=#{requestId} FOR UPDATE
        """)
    HumanRequestRow request(@Param("actor") long actor,
                            @Param("requestId") String requestId);

    @Update("""
        UPDATE human_review_requests SET response_json=#{response}
        WHERE actor_id=#{actor} AND request_id=#{requestId}
        """)
    int finishRequest(@Param("actor") long actor,
            @Param("requestId") String requestId,
            @Param("response") String response);

    @Select("""
        SELECT c.* FROM human_review_cases c JOIN videos v ON v.id=c.video_id
        WHERE c.status NOT IN ('PUBLISHED','REJECTED','CANCELLED')
          AND (v.status IN ('DELETING','DELETED') OR v.version<>c.video_version)
        ORDER BY c.id LIMIT 50
        """)
    List<HumanCaseRow> invalidCases();

    @Update("""
        UPDATE human_review_cases SET status='CANCELLED',version=version+1,
          updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status NOT IN ('PUBLISHED','REJECTED','CANCELLED')
        """)
    int cancelCase(@Param("id") long id);

    @Update("""
        UPDATE human_review_cases SET paused_from_status=status,
          status='PAUSED',version=version+1,updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status=#{expected}
        """)
    int pauseCase(@Param("id") long id,
                  @Param("expected") String expected);

    @Update("""
        UPDATE human_review_cases SET status=paused_from_status,
          paused_from_status=NULL,version=version+1,
          updated_at=UTC_TIMESTAMP(3)
        WHERE id=#{id} AND status='PAUSED'
        """)
    int resumeCase(@Param("id") long id);

    @Insert("""
        INSERT INTO human_review_faults(case_id,assignment_id,reporter_id,
          reason,description) VALUES(#{caseId},#{assignmentId},#{reporterId},
          #{reason},#{description})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int addFault(HumanFaultRow row);

    @Select("SELECT * FROM human_review_faults WHERE id=#{id} FOR UPDATE")
    HumanFaultRow lockFault(@Param("id") long id);

    @Select("""
        SELECT * FROM human_review_faults WHERE status='OPEN'
        ORDER BY created_at,id LIMIT #{size} OFFSET #{offset}
        """)
    List<HumanFaultRow> openFaults(@Param("offset") int offset,
                                   @Param("size") int size);

    @Select("SELECT COUNT(*) FROM human_review_faults WHERE status='OPEN'")
    long openFaultCount();

    @Update("""
        UPDATE human_review_faults SET status='RESOLVED',
          resolved_at=UTC_TIMESTAMP(3),resolved_by=#{admin},
          resolution=#{resolution}
        WHERE id=#{id} AND status='OPEN'
        """)
    int resolveFault(@Param("id") long id, @Param("admin") long admin,
                     @Param("resolution") String resolution);

    @Update("""
        UPDATE human_review_assignments SET status='AVAILABLE',
          reviewer_id=NULL,claimed_at=NULL,lease_until=NULL,
          version=version+1
        WHERE id=#{id} AND status='CLAIMED'
        """)
    int releaseSlot(@Param("id") long id);

    @Insert("""
        INSERT IGNORE INTO human_review_notifications(decision_id,owner_id,
          video_id,decision) VALUES(#{decisionId},#{ownerId},#{videoId},#{decision})
        """)
    int addNotification(@Param("decisionId") long decisionId,
            @Param("ownerId") long ownerId,
            @Param("videoId") long videoId,
            @Param("decision") String decision);

    @Select("""
        SELECT * FROM human_review_notifications WHERE owner_id=#{owner}
        ORDER BY id DESC LIMIT #{size} OFFSET #{offset}
        """)
    List<HumanNotificationRow> notifications(@Param("owner") long owner,
            @Param("offset") int offset, @Param("size") int size);

    @Select("SELECT COUNT(*) FROM human_review_notifications WHERE owner_id=#{owner}")
    long notificationCount(@Param("owner") long owner);

    @Select("""
        SELECT t.id FROM review_tasks t
        JOIN videos v ON v.id=t.video_id
        JOIN review_task_stages s ON s.task_id=t.id
          AND s.name='MEDIA_CHECK' AND s.status='SUCCEEDED'
        WHERE t.status IN ('SUCCEEDED','FAILED')
          AND v.status='PENDING_REVIEW' AND v.version=t.video_version
          AND NOT EXISTS (SELECT 1 FROM human_review_cases c
            WHERE c.task_id=t.id)
        ORDER BY t.id LIMIT 20
        """)
    List<Long> eligibleTasks();
}
