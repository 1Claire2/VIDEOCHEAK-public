package com.videocheak.review;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("review_tasks")
public class ReviewTaskRow {
    @TableId(type = IdType.AUTO)
    public Long id;
    public Long videoId;
    public Integer videoVersion;
    public Integer reviewRound;
    public String ruleVersion;
    public String status;
    public String currentStage;
    public Integer attempts;
    public Integer maxAttempts;
    public Integer generation;
    public String executionToken;
    public String failureCode;
    public Instant nextRunAt;
    public Instant leaseUntil;
    public Integer version;
    public Instant createdAt;
    public Instant updatedAt;
}
