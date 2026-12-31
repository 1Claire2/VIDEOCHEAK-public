package com.videocheak.user;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface AuditMapper {
    class AuditRow {
        public long id;
        public Long actorUserId;
        public Long targetUserId;
        public String action;
        public String result;
        public String reasonCode;
        public String changeReason;
        public String changesJson;
        public String requestId;
        public Instant occurredAt;
    }
    @Insert("INSERT INTO security_audit_log(actor_user_id,target_user_id,action,result,reason_code,change_reason,changes_json,request_id,occurred_at) VALUES(#{actor},#{target},#{action},#{result},#{reasonCode},#{changeReason},#{changesJson},#{requestId},UTC_TIMESTAMP(3))")
    int insert(@Param("actor") Long actor,@Param("target") Long target,@Param("action") String action,@Param("result") String result,@Param("reasonCode") String reasonCode,@Param("changeReason") String changeReason,@Param("changesJson") String changesJson,@Param("requestId") String requestId);
    String FILTER=" FROM security_audit_log WHERE occurred_at &gt;= #{from} AND occurred_at &lt; #{to} <if test='actor != null'>AND actor_user_id=#{actor}</if><if test='target != null'>AND target_user_id=#{target}</if><if test='action != null'>AND action=#{action}</if><if test='result != null'>AND result=#{result}</if>";
    @Select("<script>SELECT id,actor_user_id AS actorUserId,target_user_id AS targetUserId,action,result,reason_code AS reasonCode,change_reason AS changeReason,changes_json AS changesJson,request_id AS requestId,occurred_at AS occurredAt"+FILTER+" ORDER BY occurred_at DESC,id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<AuditRow> page(@Param("from") Instant from,@Param("to") Instant to,@Param("actor") Long actor,@Param("target") Long target,@Param("action") String action,@Param("result") String result,@Param("limit") int limit,@Param("offset") int offset);
    @Select("<script>SELECT COUNT(*)"+FILTER+"</script>")
    long count(@Param("from") Instant from,@Param("to") Instant to,@Param("actor") Long actor,@Param("target") Long target,@Param("action") String action,@Param("result") String result);
}
