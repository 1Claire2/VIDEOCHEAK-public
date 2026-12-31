package com.videocheak.media;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;

@Configuration
class MediaStorageConfig {
    @Bean S3Client s3Client(@Value("${app.media.endpoint}") String endpoint,@Value("${app.media.access-key}") String access,@Value("${app.media.secret-key}") String secret){
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access,secret))).forcePathStyle(true).build();
    }
    @Bean S3Presigner s3Presigner(@Value("${app.media.endpoint}") String endpoint,@Value("${app.media.access-key}") String access,@Value("${app.media.secret-key}") String secret){
        return S3Presigner.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access,secret))).serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }
}

@org.springframework.stereotype.Service
public class MediaStorage {
    private final S3Client s3; private final S3Presigner presigner; private final String bucket;
    public MediaStorage(S3Client s3,S3Presigner presigner,@Value("${app.media.bucket}") String bucket){this.s3=s3;this.presigner=presigner;this.bucket=bucket;}
    public String start(String key,String contentType){ensureBucket();return s3.createMultipartUpload(b->b.bucket(bucket).key(key).contentType(contentType)).uploadId();}
    private void ensureBucket(){try{s3.headBucket(b->b.bucket(bucket));}catch(S3Exception e){if(e.statusCode()!=404)throw e;try{s3.createBucket(b->b.bucket(bucket));}catch(S3Exception race){if(race.statusCode()!=409)throw race;}}}
    public Map<String,Object> partUrl(String key,String uploadId,int number){
        var req=UploadPartRequest.builder().bucket(bucket).key(key).uploadId(uploadId).partNumber(number).build();
        var signed=presigner.presignUploadPart(UploadPartPresignRequest.builder().signatureDuration(Duration.ofMinutes(10)).uploadPartRequest(req).build());
        return Map.of("method","PUT","url",signed.url().toString(),"requiredHeaders",signed.signedHeaders(),"expiresAt",Instant.now().plus(Duration.ofMinutes(10)));
    }
    public List<Part> parts(String key,String uploadId){
        var result=new ArrayList<Part>(); Integer marker=null;
        do {var request=ListPartsRequest.builder().bucket(bucket).key(key).uploadId(uploadId).partNumberMarker(marker).build();var page=s3.listParts(request);result.addAll(page.parts().stream().map(p->new Part(p.partNumber(),p.size(),p.eTag())).toList());marker=page.isTruncated()?page.nextPartNumberMarker():null;}while(marker!=null);
        return result;
    }
    public void complete(String key,String uploadId,List<Part> parts){
        var list=parts.stream().map(p->CompletedPart.builder().partNumber(p.number()).eTag(p.eTag()).build()).toList();
        s3.completeMultipartUpload(b->b.bucket(bucket).key(key).uploadId(uploadId).multipartUpload(CompletedMultipartUpload.builder().parts(list).build()));
    }
    public void abort(String key,String uploadId){s3.abortMultipartUpload(b->b.bucket(bucket).key(key).uploadId(uploadId));}
    public List<Multipart> staleMultipartUploads(Instant before){
        var result=new ArrayList<Multipart>();String keyMarker=null;String uploadMarker=null;
        do {
            var request=ListMultipartUploadsRequest.builder().bucket(bucket).prefix("original/").keyMarker(keyMarker).uploadIdMarker(uploadMarker).build();
            var page=s3.listMultipartUploads(request);
            for(var upload:page.uploads())if(upload.initiated()!=null&&upload.initiated().isBefore(before))result.add(new Multipart(upload.key(),upload.uploadId()));
            keyMarker=page.isTruncated()?page.nextKeyMarker():null;
            uploadMarker=page.isTruncated()?page.nextUploadIdMarker():null;
        }while(keyMarker!=null);
        return result;
    }
    public long size(String key){return s3.headObject(b->b.bucket(bucket).key(key)).contentLength();}
    public boolean exists(String key){try{size(key);return true;}catch(NoSuchKeyException e){return false;}catch(S3Exception e){if(e.statusCode()==404)return false;throw e;}}
    public void delete(String key){s3.deleteObject(b->b.bucket(bucket).key(key));}
    public String readUrl(String key){return readUrl(key,Duration.ofMinutes(10));}
    public String readUrl(String key,Duration lifetime){return presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(lifetime).getObjectRequest(b->b.bucket(bucket).key(key)).build()).url().toString();}
    public void putEvidence(String key, byte[] data, String contentType) {
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key)
                .contentType(contentType).build(),
                software.amazon.awssdk.core.sync.RequestBody.fromBytes(data));
    }
    public byte[] readEvidence(String key, long maxBytes) {
        if (size(key) > maxBytes) {
            throw new IllegalArgumentException("Evidence image too large");
        }
        return s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray();
    }
    public record Part(int number,long sizeBytes,String eTag){}
    public record Multipart(String key,String uploadId){}
}
