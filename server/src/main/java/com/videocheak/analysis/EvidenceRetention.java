package com.videocheak.analysis;

import com.videocheak.media.MediaStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class EvidenceRetention {
    private static final Logger log = LoggerFactory.getLogger(EvidenceRetention.class);
    private final AnalysisMapper mapper;
    private final MediaStorage storage;
    private final int days;

    EvidenceRetention(AnalysisMapper mapper, MediaStorage storage,
                      @Value("${app.analysis.evidence-retention-days:30}") int days) {
        if (days < 1) throw new IllegalArgumentException("Invalid evidence retention");
        this.mapper = mapper;
        this.storage = storage;
        this.days = days;
    }

    @Scheduled(initialDelay = 3600000, fixedDelay = 3600000)
    void clean() {
        for (EvidenceRow evidence : mapper.expiredArtifacts(days)) {
            try {
                storage.delete(evidence.objectKey);
                mapper.clearArtifact(evidence.id, evidence.objectKey);
            } catch (Exception error) {
                log.warn("Evidence cleanup deferred evidence={}", evidence.id);
            }
        }
    }
}
