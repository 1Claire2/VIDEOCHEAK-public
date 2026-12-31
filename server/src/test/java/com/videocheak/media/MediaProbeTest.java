package com.videocheak.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MediaProbeTest {
    private final MediaProbe probe=new MediaProbe("ffprobe",new ObjectMapper());

    private byte[] metadata(String duration,String streams){
        return ("{\"format\":{\"format_name\":\"mov,mp4\",\"duration\":\""+duration+"\"},\"streams\":"+streams+"}").getBytes(StandardCharsets.UTF_8);
    }

    @Test void acceptsTwoHourBoundaryAndAudioTracks() throws Exception {
        var parsed=probe.parse(metadata("7200.000","[{\"codec_type\":\"video\",\"codec_name\":\"h264\"},{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"aac\",\"channels\":2,\"tags\":{\"language\":\"chi\"}}]"));
        assertEquals(7_200_000,parsed.durationMs());
        assertEquals("h264",parsed.videoCodec());
        assertTrue(parsed.audioTracksJson().contains("chi"));
    }

    @Test void rejectsOverTwoHoursAndMissingVideo() {
        assertThrows(MediaProbe.TooLongException.class,()->probe.parse(metadata("7200.001","[{\"codec_type\":\"video\",\"codec_name\":\"h264\"}]")));
        assertThrows(MediaProbe.InvalidMediaException.class,()->probe.parse(metadata("30","[{\"codec_type\":\"audio\",\"codec_name\":\"aac\"}]")));
    }
}
