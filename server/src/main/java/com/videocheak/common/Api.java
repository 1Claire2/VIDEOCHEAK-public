package com.videocheak.common;

import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;

public final class Api {
    private Api() {}
    public record Detail(String field, String reason, String message) {}
    public record Body(String code, String message, Object data, List<Detail> details, String requestId, Instant timestamp) {}
    public static Body ok(Object data, String id) { return new Body("OK", "操作成功", data, List.of(), id, Instant.now()); }
    public static Body error(String code, String message, List<Detail> details, String id) { return new Body(code, message, null, details, id, Instant.now()); }
    public static class Problem extends RuntimeException {
        public final HttpStatus status;
        public final String code;
        public final List<Detail> details;
        public Problem(HttpStatus status, String code, String message) { this(status,code,message,List.of()); }
        public Problem(HttpStatus status, String code, String message,List<Detail> details) { super(message); this.status=status; this.code=code; this.details=details; }
    }
    public static Problem bad(String code, String message) { return new Problem(HttpStatus.BAD_REQUEST,code,message); }
    public static Problem forbidden(String code, String message) { return new Problem(HttpStatus.FORBIDDEN,code,message); }
    public static Problem conflict(String code, String message) { return new Problem(HttpStatus.CONFLICT,code,message); }
}
