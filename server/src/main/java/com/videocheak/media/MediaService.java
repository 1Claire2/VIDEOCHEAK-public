package com.videocheak.media;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.common.Api;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.core.exception.SdkException;

@Service
public class MediaService {
    private final UploadMapper uploads; private final VideoMapper videos; private final MediaEventMapper events;
    private final MediaStorage storage; private final ObjectMapper json; private final long maxSize; private final long partSize;
    public MediaService(UploadMapper uploads,VideoMapper videos,MediaEventMapper events,MediaStorage storage,ObjectMapper json,
        @Value("${app.media.max-size-bytes}") long maxSize,@Value("${app.media.part-size-bytes}") long partSize){
        this.uploads=uploads;this.videos=videos;this.events=events;this.storage=storage;this.json=json;this.maxSize=maxSize;this.partSize=partSize;
        if(maxSize<1||partSize<5*1024*1024L||partSize>5L*1024*1024*1024)throw new IllegalArgumentException("Invalid media size configuration");
    }
    public record Start(String clientRequestId,String fileName,Long sizeBytes,String contentType,String clientFingerprint){}
    public record StartResult(boolean created,Map<String,Object> view){}
    public StartResult start(long owner,Start input){
        if(input==null||input.clientRequestId()==null||!input.clientRequestId().matches("[0-9a-fA-F-]{36}"))throw Api.bad("VALIDATION_FAILED","clientRequestId 必须是 UUID");
        try{UUID.fromString(input.clientRequestId());}catch(Exception e){throw Api.bad("VALIDATION_FAILED","clientRequestId 必须是 UUID");}
        String name=input.fileName()==null?"":input.fileName().trim();
        if(name.isEmpty()||name.length()>255||name.contains("/")||name.contains("\\")||name.codePoints().anyMatch(Character::isISOControl))throw Api.bad("VALIDATION_FAILED","文件名无效");
        if(input.sizeBytes()==null||input.sizeBytes()<1)throw Api.bad("VALIDATION_FAILED","文件大小无效");
        if(input.sizeBytes()>maxSize)throw new Api.Problem(HttpStatus.PAYLOAD_TOO_LARGE,"FILE_TOO_LARGE","文件超过大小上限");
        String type=input.contentType()==null?"":input.contentType().trim();if(!type.startsWith("video/")||type.length()>128)throw Api.bad("VALIDATION_FAILED","文件类型无效");
        if(input.clientFingerprint()!=null&&input.clientFingerprint().length()>128)throw Api.bad("VALIDATION_FAILED","文件指纹无效");
        var existing=uploads.byRequest(owner,input.clientRequestId());
        if(existing!=null)return new StartResult(false,matching(existing,name,input)?view(existing):conflict());
        long count=(input.sizeBytes()+partSize-1)/partSize;
        if(count>10000)throw new Api.Problem(HttpStatus.PAYLOAD_TOO_LARGE,"FILE_TOO_LARGE","分片数量超过上限");
        var row=new UploadRow();row.id=UUID.randomUUID().toString();row.ownerId=owner;row.clientRequestId=input.clientRequestId();row.fileName=name;row.contentType=type;row.sizeBytes=input.sizeBytes();row.partSizeBytes=partSize;row.partCount=(int)count;row.clientFingerprint=input.clientFingerprint();row.objectKey="original/"+owner+"/"+row.id;row.status="UPLOADING";row.attempts=0;row.createdAt=Instant.now();row.updatedAt=row.createdAt;row.expiresAt=row.createdAt.plus(Duration.ofHours(24));
        try{row.storageUploadId=storage.start(row.objectKey,type);}catch(SdkException e){throw unavailable();}
        try{uploads.insert(row);}catch(DuplicateKeyException e){safeAbort(row);existing=uploads.byRequest(owner,input.clientRequestId());if(existing!=null)return new StartResult(false,matching(existing,name,input)?view(existing):conflict());throw e;}
        catch(RuntimeException e){safeAbort(row);throw e;}
        return new StartResult(true,view(row));
    }
    private Map<String,Object> conflict(){throw Api.conflict("UPLOAD_REQUEST_CONFLICT","同一请求编号的文件信息不一致");}
    private boolean matching(UploadRow r,String name,Start b){return r.fileName.equals(name)&&r.sizeBytes.equals(b.sizeBytes())&&r.contentType.equals(b.contentType())&&java.util.Objects.equals(r.clientFingerprint,b.clientFingerprint());}
    private void safeAbort(UploadRow r){try{storage.abort(r.objectKey,r.storageUploadId);}catch(Exception ignored){}}
    public Map<String,Object> partUrl(long owner,String id,int number){var row=owned(owner,id);checkExpiry(row);if(!row.status.equals("UPLOADING"))throw Api.conflict("UPLOAD_STATE_CONFLICT","上传状态不允许继续传片");if(number<1||number>row.partCount)throw Api.bad("VALIDATION_FAILED","分片编号无效");uploads.touch(id);try{return storage.partUrl(row.objectKey,row.storageUploadId,number);}catch(SdkException e){throw unavailable();}}
    public Map<String,Object> upload(long owner,String id){return view(owned(owner,id));}
    public Map<String,Object> complete(long owner,String id){
        var row=owned(owner,id);checkExpiry(row);if(row.status.equals("READY")||row.status.equals("COMPLETING")||row.status.equals("VERIFYING"))return view(row);
        if(!row.status.equals("UPLOADING"))throw Api.conflict("UPLOAD_STATE_CONFLICT","上传状态不允许完成");
        var parts=parts(row);if(parts.size()!=row.partCount)throw Api.conflict("UPLOAD_PARTS_INCOMPLETE","分片尚未全部上传");
        validateParts(row,parts);
        if(uploads.move(id,"UPLOADING","COMPLETING",null)!=1)return view(owned(owner,id));
        return view(owned(owner,id));
    }
    public Map<String,Object> cancel(long owner,String id){
        var row=owned(owner,id);checkExpiry(row);if(row.status.equals("CANCELLING")||row.status.equals("CANCELLED"))return view(row);
        if(!row.status.equals("UPLOADING"))throw Api.conflict("UPLOAD_STATE_CONFLICT","上传状态不允许取消");
        uploads.move(id,"UPLOADING","CANCELLING",null);return view(owned(owner,id));
    }
    public Map<String,Object> view(UploadRow row){
        List<MediaStorage.Part> parts=row.status.equals("UPLOADING")?parts(row):List.of();
        var present=new java.util.HashSet<Integer>();var shown=new ArrayList<Map<String,Object>>();
        for(var p:parts){present.add(p.number());shown.add(Map.of("partNumber",p.number(),"sizeBytes",p.sizeBytes()));}
        var missing=new ArrayList<Integer>();if(row.status.equals("UPLOADING"))for(int i=1;i<=row.partCount;i++)if(!present.contains(i))missing.add(i);
        var out=new LinkedHashMap<String,Object>();out.put("uploadId",row.id);out.put("clientRequestId",row.clientRequestId);out.put("fileName",row.fileName);out.put("sizeBytes",row.sizeBytes);out.put("partSizeBytes",row.partSizeBytes);out.put("partCount",row.partCount);out.put("uploadedParts",shown);out.put("missingParts",missing);out.put("status",row.status);out.put("videoId",row.videoId==null?null:String.valueOf(row.videoId));out.put("failureCode",row.failureCode);out.put("createdAt",row.createdAt);out.put("updatedAt",row.updatedAt);out.put("expiresAt",row.expiresAt);return out;
    }
    private List<MediaStorage.Part> parts(UploadRow row){try{return storage.parts(row.objectKey,row.storageUploadId);}catch(SdkException e){throw unavailable();}}
    public void validateParts(UploadRow row,List<MediaStorage.Part> parts){
        if(parts.size()!=row.partCount)throw Api.conflict("UPLOAD_PARTS_INCOMPLETE","分片尚未全部上传");
        long total=0;for(int i=0;i<parts.size();i++){var p=parts.get(i);long expected=i==row.partCount-1?row.sizeBytes-row.partSizeBytes*i:row.partSizeBytes;if(p.number()!=i+1||p.sizeBytes()!=expected)throw Api.conflict("UPLOAD_PARTS_INCOMPLETE","分片大小或编号不一致");total+=p.sizeBytes();}
        if(total!=row.sizeBytes)throw Api.conflict("UPLOAD_PARTS_INCOMPLETE","文件大小不一致");
    }
    private UploadRow owned(long owner,String id){var r=uploads.owned(id,owner);if(r==null)throw new Api.Problem(HttpStatus.NOT_FOUND,"UPLOAD_NOT_FOUND","上传会话不存在");return r;}
    private void checkExpiry(UploadRow row){if(row.status.equals("UPLOADING")&&row.expiresAt.isBefore(Instant.now()))throw new Api.Problem(HttpStatus.GONE,"UPLOAD_EXPIRED","上传会话已过期");}
    public Map<String,Object> page(long owner,int page,int size,String status){if(page<1||page>10000||size<1||size>100||status!=null&&!List.of("PENDING_REVIEW","PUBLISHED","REJECTED","DELETING").contains(status))throw Api.bad("VALIDATION_FAILED","查询参数无效");return Map.of("items",videos.page(owner,status,(page-1)*size,size).stream().map(this::videoView).toList(),"page",page,"pageSize",size,"total",videos.count(owner,status));}
    public Map<String,Object> video(long owner,long id){return videoView(ownedVideo(owner,id));}
    private VideoRow ownedVideo(long owner,long id){var row=videos.owned(id,owner);if(row==null)throw new Api.Problem(HttpStatus.NOT_FOUND,"VIDEO_NOT_FOUND","视频不存在");return row;}
    private Map<String,Object> videoView(VideoRow r){var out=new LinkedHashMap<String,Object>();out.put("videoId",String.valueOf(r.id));out.put("ownerId",String.valueOf(r.ownerId));out.put("fileName",r.fileName);out.put("sizeBytes",r.sizeBytes);out.put("durationMs",r.durationMs);out.put("format",r.formatName);out.put("videoCodec",r.videoCodec);try{out.put("audioTracks",json.readTree(r.audioTracks));}catch(JsonProcessingException e){throw new IllegalStateException(e);}out.put("version",r.version);out.put("status",r.status);out.put("createdAt",r.createdAt);return out;}
    public Map<String,Object> sourceUrl(long owner,long id){var r=ownedVideo(owner,id);if(!List.of("PENDING_REVIEW","PUBLISHED","REJECTED").contains(r.status))throw Api.conflict("UPLOAD_STATE_CONFLICT","视频不可读取");try{return Map.of("url",storage.readUrl(r.objectKey),"expiresAt",Instant.now().plus(Duration.ofMinutes(10)));}catch(SdkException e){throw unavailable();}}
    public Map<String,Object> delete(long owner,long id){var r=ownedVideo(owner,id);if(r.status.equals("DELETING"))return Map.of("videoId",String.valueOf(id),"status","DELETING");if(videos.markDeleting(id,owner)!=1)throw Api.conflict("UPLOAD_STATE_CONFLICT","视频状态不允许删除");return Map.of("videoId",String.valueOf(id),"status","DELETING");}
    @Transactional public void ready(UploadRow row,MediaProbe.Metadata metadata){
        var current=uploads.byId(row.id);if(current==null||!current.status.equals("VERIFYING"))return;
        var video=new VideoRow();video.ownerId=row.ownerId;video.uploadId=row.id;video.fileName=row.fileName;video.objectKey=row.objectKey;video.sizeBytes=row.sizeBytes;video.durationMs=metadata.durationMs();video.formatName=metadata.format();video.videoCodec=metadata.videoCodec();video.audioTracks=metadata.audioTracksJson();video.version=0;video.status="PENDING_REVIEW";video.createdAt=Instant.now();videos.insert(video);
        if(uploads.ready(row.id,video.id)!=1)throw new IllegalStateException("Upload state changed");
        events.ready("VIDEO_READY:"+row.id,video.id);
    }
    public static Api.Problem unavailable(){return new Api.Problem(HttpStatus.SERVICE_UNAVAILABLE,"OBJECT_STORAGE_UNAVAILABLE","对象存储暂不可用");}
}
