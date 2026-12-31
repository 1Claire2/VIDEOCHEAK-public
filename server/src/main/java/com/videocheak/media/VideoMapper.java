package com.videocheak.media;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface VideoMapper extends BaseMapper<VideoRow> {
    @Select("select * from videos where id=#{id} and owner_id=#{owner} and status <> 'DELETED'")
    VideoRow owned(@Param("id") long id,@Param("owner") long owner);
    @Select("select * from videos where owner_id=#{owner} and (#{status} is null or status=#{status}) and status <> 'DELETED' order by id desc limit #{size} offset #{offset}")
    List<VideoRow> page(@Param("owner") long owner,@Param("status") String status,@Param("offset") int offset,@Param("size") int size);
    @Select("select count(*) from videos where owner_id=#{owner} and (#{status} is null or status=#{status}) and status <> 'DELETED'")
    long count(@Param("owner") long owner,@Param("status") String status);
    @Select("select * from videos where status='DELETING' order by id limit 20")
    List<VideoRow> deleting();
    @Update("update videos set status='DELETING' where id=#{id} and owner_id=#{owner} and status in ('PENDING_REVIEW','PUBLISHED','REJECTED')")
    int markDeleting(@Param("id") long id,@Param("owner") long owner);
    @Update("""
        UPDATE videos SET status=#{status} WHERE id=#{id}
          AND version=#{version} AND status='PENDING_REVIEW'
        """)
    int finalizeReview(@Param("id") long id,
            @Param("version") int version, @Param("status") String status);
    @Update("update videos set status='DELETED',deleted_at=now(3) where id=#{id} and status='DELETING'")
    int markDeleted(@Param("id") long id);
}
