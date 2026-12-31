package com.videocheak.review;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ReviewActionMapper {
    @Insert("""
        INSERT INTO review_task_actions(task_id,actor_id,action,reason,occurred_at)
        VALUES(#{taskId},#{actorId},#{action},#{reason},UTC_TIMESTAMP(3))
        """)
    int add(@Param("taskId") long taskId, @Param("actorId") Long actorId,
            @Param("action") String action, @Param("reason") String reason);
}
