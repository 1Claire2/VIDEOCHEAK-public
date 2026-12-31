package com.videocheak.media;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("videos")
public class VideoRow {
    @TableId(type=IdType.AUTO) public Long id;
    public Long ownerId; public String uploadId; public String fileName; public String objectKey;
    public Long sizeBytes; public Long durationMs; public String formatName; public String videoCodec;
    public String audioTracks; public Integer version; public String status; public Instant createdAt; public Instant deletedAt;
}
