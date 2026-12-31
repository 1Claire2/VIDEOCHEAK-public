package com.videocheak.media;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("video_uploads")
public class UploadRow {
    @TableId public String id;
    public Long ownerId; public String clientRequestId; public String fileName; public String contentType;
    public Long sizeBytes; public Long partSizeBytes; public Integer partCount; public String clientFingerprint;
    public String objectKey; public String storageUploadId; public String status; public Long videoId;
    public String failureCode; public Integer attempts; public Instant leaseUntil;
    public Instant createdAt; public Instant updatedAt; public Instant expiresAt;
    public Instant cleanupDueAt; public Instant cleanupLeaseUntil;
    public String cleanupToken;
    public Integer cleanupAttempts; public Instant cleanupCompletedAt;
    public String cleanupFailureCode;
}
