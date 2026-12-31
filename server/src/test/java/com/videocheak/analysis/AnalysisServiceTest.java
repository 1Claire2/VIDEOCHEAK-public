package com.videocheak.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.review.ReviewTaskMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class AnalysisServiceTest {
    @Test
    void separatesLaterContactExceptionFromOutboundInvitation() {
        var outbound = hit("ASR", 39_150, 52_450,
                Set.of("EXTERNAL_CHANNEL"));
        var contact = hit("OCR", 55_560, 58_000,
                Set.of("CONTACT"));
        var contactAgain = hit("OCR", 57_560, 60_000,
                Set.of("CONTACT"));

        var groups = AnalysisService.group(List.of(
                contactAgain, outbound, contact));

        assertEquals(2, groups.size());
        assertEquals(39_150, groups.get(0).start);
        assertEquals(52_450, groups.get(0).end);
        assertEquals(Set.of("EXTERNAL_CHANNEL"), groups.get(0).types);
        assertEquals(55_560, groups.get(1).start);
        assertEquals(60_000, groups.get(1).end);
        assertEquals(Set.of("CONTACT"), groups.get(1).types);
    }

    @Test
    void keepsAdjacentComplementaryEvidenceTogether() {
        var groups = AnalysisService.group(List.of(
                hit("ASR", 10_000, 12_000, Set.of("EXTERNAL_CHANNEL")),
                hit("OCR", 13_000, 14_000, Set.of("CONTACT"))));

        assertEquals(1, groups.size());
        assertEquals(Set.of("EXTERNAL_CHANNEL", "CONTACT"),
                groups.getFirst().types);
    }

    private static AdEvidenceProcessor.Hit hit(String source, long start,
            long end, Set<String> types) {
        return new AdEvidenceProcessor.Hit(source, start, end,
                "sample", "sample", null, null, "test", types, null);
    }

    @Test
    void findsPersistedAnalysisAfterConfiguredVersionChanges() {
        AnalysisMapper mapper = mock(AnalysisMapper.class);
        AnalysisTaskRow persisted = new AnalysisTaskRow();
        persisted.id = 14L;
        persisted.analysisVersion = "v1";
        when(mapper.latestByTask(15L, 1)).thenReturn(persisted);

        AnalysisService service = new AnalysisService(
                mapper,
                mock(ReviewTaskMapper.class),
                mock(VideoMapper.class),
                mock(MediaStorage.class),
                mock(AdEvidenceProcessor.class),
                mock(TransactionTemplate.class),
                "v2-long5s");

        assertEquals("14", service.analysisId(15L, 1));
        verify(mapper).latestByTask(15L, 1);
    }
}
