package com.videocheak.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ReviewRecovery {
    private static final Logger log = LoggerFactory.getLogger(ReviewRecovery.class);
    private final ReviewTaskMapper tasks;
    private final ReviewTaskService service;

    public ReviewRecovery(ReviewTaskMapper tasks, ReviewTaskService service) {
        this.tasks = tasks;
        this.service = service;
    }

    @Scheduled(fixedDelay = 10000)
    public void recover() {
        for (ReviewTaskRow task : tasks.deletedVideos()) {
            try {
                service.cancel(task.id);
            } catch (Exception error) {
                log.warn("Review cancellation deferred task={}", task.id, error);
            }
        }
        for (ReviewTaskRow task : tasks.expiredLeases()) {
            try {
                recoverExpiredTask(task.id);
            } catch (Exception error) {
                log.warn("Review lease recovery deferred task={}", task.id, error);
            }
        }
        for (ReviewTaskRow task : tasks.dueRetries()) {
            try {
                service.requeue(task);
            } catch (Exception error) {
                log.warn("Review retry deferred task={}", task.id, error);
            }
        }
    }

    void recoverExpiredTask(long taskId) {
        ReviewTaskRow task = tasks.expiredLease(taskId);
        if (task != null) {
            service.timeoutExpired(task.id, task.executionToken);
        }
    }
}
