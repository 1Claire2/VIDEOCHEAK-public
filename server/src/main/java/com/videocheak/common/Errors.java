package com.videocheak.common;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class Errors {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(Errors.class);
    private final com.videocheak.user.FailureAuditRecorder failureAudit;
    public Errors(com.videocheak.user.FailureAuditRecorder failureAudit){this.failureAudit=failureAudit;}
    @ExceptionHandler(Api.Problem.class)
    ResponseEntity<Api.Body> problem(Api.Problem e, HttpServletRequest req) {try{failureAudit.record(req,e);}catch(Exception auditError){log.warn("Failed to persist failure audit for request {}",RequestIdFilter.id(req));}var builder=ResponseEntity.status(e.status);if(e instanceof com.videocheak.security.RateLimiter.RateLimited limited)builder.header("Retry-After",String.valueOf(limited.retryAfterSeconds));return builder.body(Api.error(e.code,e.getMessage(),e.details,RequestIdFilter.id(req))); }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Api.Body> invalid(MethodArgumentNotValidException e, HttpServletRequest req) {
        var details=e.getBindingResult().getFieldErrors().stream().map(x->new Api.Detail(x.getField(),"INVALID_FORMAT","字段不符合要求")).toList();
        return ResponseEntity.badRequest().body(Api.error("VALIDATION_FAILED","请求参数不符合要求",details,RequestIdFilter.id(req)));
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Api.Body> malformed(HttpMessageNotReadableException e,HttpServletRequest req) {
        Throwable cause=e.getMostSpecificCause();
        if(cause instanceof UnrecognizedPropertyException unknown)return ResponseEntity.badRequest().body(Api.error("VALIDATION_FAILED","请求参数不符合要求",List.of(new Api.Detail(unknown.getPropertyName(),"UNKNOWN_FIELD","未知字段")),RequestIdFilter.id(req)));
        return ResponseEntity.badRequest().body(Api.error("MALFORMED_JSON","JSON 无法解析",List.of(),RequestIdFilter.id(req)));
    }
    @ExceptionHandler({MissingServletRequestParameterException.class,MethodArgumentTypeMismatchException.class})
    ResponseEntity<Api.Body> parameter(HttpServletRequest req){return ResponseEntity.badRequest().body(Api.error("VALIDATION_FAILED","请求参数不符合要求",List.of(),RequestIdFilter.id(req)));}
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Api.Body> method(HttpRequestMethodNotSupportedException e,HttpServletRequest req){var builder=ResponseEntity.status(405);if(e.getSupportedMethods()!=null)builder.header("Allow",String.join(", ",e.getSupportedMethods()));return builder.body(Api.error("METHOD_NOT_ALLOWED","不支持该请求方法",List.of(),RequestIdFilter.id(req)));}
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Api.Body> media(HttpServletRequest req){return ResponseEntity.status(415).body(Api.error("UNSUPPORTED_MEDIA_TYPE","请求内容类型不支持",List.of(),RequestIdFilter.id(req)));}
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Api.Body> tooLarge(HttpServletRequest req){return ResponseEntity.status(413).body(Api.error("PAYLOAD_TOO_LARGE","请求体过大",List.of(),RequestIdFilter.id(req)));}
    @ExceptionHandler(NoHandlerFoundException.class)
    ResponseEntity<Api.Body> notFound(HttpServletRequest req){return ResponseEntity.status(404).body(Api.error("ENDPOINT_NOT_FOUND","接口不存在",List.of(),RequestIdFilter.id(req)));}
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Api.Body> dependency(HttpServletRequest req) { return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Api.error("DEPENDENCY_UNAVAILABLE","服务暂不可用",List.of(),RequestIdFilter.id(req))); }
    @ExceptionHandler(software.amazon.awssdk.core.exception.SdkException.class)
    ResponseEntity<Api.Body> objectStorage(HttpServletRequest req) { return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Api.error("OBJECT_STORAGE_UNAVAILABLE","对象存储暂不可用",List.of(),RequestIdFilter.id(req))); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<Api.Body> unexpected(Exception e, HttpServletRequest req) { return ResponseEntity.status(500).body(Api.error("INTERNAL_ERROR","服务器异常",List.of(),RequestIdFilter.id(req))); }
}
