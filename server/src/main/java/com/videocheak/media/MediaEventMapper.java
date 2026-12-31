package com.videocheak.media;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface MediaEventMapper {
    @Insert("insert into media_events(event_key,event_type,video_id,status,created_at) values(#{key},'VIDEO_READY',#{videoId},'PENDING',UTC_TIMESTAMP(3))")
    int ready(@Param("key") String key,@Param("videoId") long videoId);
}
