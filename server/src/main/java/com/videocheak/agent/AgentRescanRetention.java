package com.videocheak.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.media.MediaStorage;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class AgentRescanRetention {
    private static final Logger log = LoggerFactory.getLogger(
            AgentRescanRetention.class);
    private final AgentReviewMapper mapper;
    private final MediaStorage storage;
    private final ObjectMapper json;
    private final int days;

    AgentRescanRetention(AgentReviewMapper mapper, MediaStorage storage,
            ObjectMapper json,
            @Value("${app.analysis.evidence-retention-days:30}") int days) {
        this.mapper = mapper;
        this.storage = storage;
        this.json = json;
        this.days = days;
    }

    @Scheduled(initialDelay = 3600000, fixedDelay = 3600000)
    void clean() {
        for (AgentRescanRow row : mapper.expiredRescans(days)) {
            try {
                List<String> keys = json.readValue(row.snapshotKeysJson,
                        new TypeReference<List<String>>() { });
                for (String key : keys) storage.delete(key);
                mapper.clearRescanImages(row.id, row.snapshotKeysJson);
            } catch (Exception error) {
                log.warn("Agent rescan cleanup deferred id={}", row.id);
            }
        }
    }
}
