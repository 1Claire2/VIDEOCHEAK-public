package com.videocheak.user;

import com.videocheak.common.Api;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.springframework.http.HttpStatus;

public final class Fields {
    private Fields() {}
    public static String username(String value) {
        if(value==null) throw bad("username","REQUIRED");
        String x=value.trim().toLowerCase(Locale.ROOT);
        if(!x.matches("^[a-z][a-z0-9_]{3,31}$")) throw bad("username","INVALID_FORMAT");
        return x;
    }
    public static String display(String x) {
        if(x==null) throw bad("displayName","REQUIRED"); x=x.trim();
        if(x.isEmpty() || x.codePointCount(0,x.length())>40 || x.codePoints().anyMatch(Character::isISOControl)) throw bad("displayName","OUT_OF_RANGE");
        return x;
    }
    public static String password(String x) {return password(x,"password");}
    public static String password(String x,String field) {
        if(x==null)throw bad(field,"REQUIRED");
        if(x.codePointCount(0,x.length())<12 || x.codePointCount(0,x.length())>64 || x.getBytes(StandardCharsets.UTF_8).length>72 || x.codePoints().anyMatch(Character::isISOControl)) throw bad(field,"OUT_OF_RANGE");
        return x;
    }
    public static String currentPassword(String x) {
        if(x==null)throw bad("currentPassword","REQUIRED");
        if(x.isEmpty() || x.getBytes(StandardCharsets.UTF_8).length>72) throw bad("currentPassword","OUT_OF_RANGE"); return x;
    }
    public static int version(Integer v) { if(v==null) throw bad("version","REQUIRED");if(v<0)throw bad("version","OUT_OF_RANGE"); return v; }
    public static String reason(String x) { if(x==null) throw bad("reason","REQUIRED"); x=x.trim(); if(x.isEmpty() || x.codePointCount(0,x.length())>200 || x.codePoints().anyMatch(Character::isISOControl)) throw bad("reason","OUT_OF_RANGE"); return x; }
    public static long id(String x) { try { long v=Long.parseLong(x); if(v>0 && x.matches("[1-9][0-9]*")) return v; } catch(Exception ignored) {} throw bad("userId","INVALID_FORMAT"); }
    public static Api.Problem bad() { return new Api.Problem(HttpStatus.BAD_REQUEST,"VALIDATION_FAILED","请求参数不符合要求"); }
    public static Api.Problem bad(String field,String reason) { return new Api.Problem(HttpStatus.BAD_REQUEST,"VALIDATION_FAILED","请求参数不符合要求",java.util.List.of(new Api.Detail(field,reason,"字段不符合要求"))); }
}
