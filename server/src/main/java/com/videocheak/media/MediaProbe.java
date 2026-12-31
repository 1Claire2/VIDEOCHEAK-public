package com.videocheak.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MediaProbe {
    private final String executable; private final ObjectMapper json;
    public MediaProbe(@Value("${app.media.ffprobe}") String executable,ObjectMapper json){this.executable=executable;this.json=json;}
    public Metadata probe(String url) throws IOException,InterruptedException {
        var command=List.of(executable,"-v","error","-show_entries","format=format_name,duration:stream=index,codec_type,codec_name,channels:stream_tags=language","-of","json",url);
        Path outputFile=Files.createTempFile("videocheak-ffprobe-", ".json");
        try {
            var process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(outputFile.toFile()).start();
            try {
            if(!process.waitFor(60,TimeUnit.SECONDS))throw new IOException("ffprobe timeout");
            if(process.exitValue()!=0)throw new InvalidMediaException();
            if(Files.size(outputFile)>262144)throw new InvalidMediaException();
            var output=Files.readAllBytes(outputFile);
            return parse(output);
            } finally {process.destroyForcibly();}
        } finally {Files.deleteIfExists(outputFile);}
    }
    Metadata parse(byte[] output) throws IOException {
            var root=json.readTree(output);var format=root.path("format");
            double seconds=format.path("duration").asDouble(-1);
            if(!Double.isFinite(seconds)||seconds<=0)throw new InvalidMediaException();
            long duration=(long)Math.ceil(seconds*1000);
            if(duration>7_200_000)throw new TooLongException();
            String videoCodec=null;var tracks=new ArrayList<Map<String,Object>>();
            for(var stream:root.path("streams")){
                String type=stream.path("codec_type").asText();
                if(type.equals("video")&&videoCodec==null)videoCodec=stream.path("codec_name").asText();
                if(type.equals("audio")){var track=new java.util.LinkedHashMap<String,Object>();track.put("index",stream.path("index").asInt());track.put("codec",stream.path("codec_name").asText());if(stream.has("channels"))track.put("channels",stream.path("channels").asInt());if(stream.path("tags").has("language"))track.put("language",stream.path("tags").path("language").asText());tracks.add(track);}
            }
            if(videoCodec==null||videoCodec.isBlank())throw new InvalidMediaException();
            return new Metadata(duration,format.path("format_name").asText("unknown"),videoCodec,json.writeValueAsString(tracks));
    }
    public record Metadata(long durationMs,String format,String videoCodec,String audioTracksJson){}
    public static class InvalidMediaException extends RuntimeException{}
    public static class TooLongException extends RuntimeException{}
}
