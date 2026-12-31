package com.videocheak.review;

import java.time.Instant;

public class ReviewEventRow {
    public Long id;
    public String eventKey;
    public String eventType;
    public Long videoId;
    public Long taskId;
    public Integer generation;
    public Integer expectedAttempts;
    public String status;
    public Integer attempts;
    public Instant availableAt;
    public Instant leaseUntil;
}
