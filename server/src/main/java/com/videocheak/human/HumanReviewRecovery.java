package com.videocheak.human;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HumanReviewRecovery {
    private final HumanReviewService service;

    public HumanReviewRecovery(HumanReviewService service) {
        this.service = service;
    }

    @Scheduled(initialDelay = 10000, fixedDelay = 30000)
    public void reconcile() {
        service.reconcile();
    }
}
