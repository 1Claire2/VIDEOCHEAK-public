package com.videocheak.user;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.common.Api;
import com.videocheak.security.CurrentUser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class UserService {
    private final UserStore users;
    private final UserMapper userMapper;
    private final TicketMapper tickets;
    private final AuditMapper audits;
    private final RevocationMapper revocations;
    private final PasswordEncoder encoder;
    private final CurrentUser current;
    private final ObjectMapper json;
    private final SecureRandom random=new SecureRandom();
    public UserService(UserStore users,UserMapper userMapper,TicketMapper tickets,AuditMapper audits,RevocationMapper revocations,PasswordEncoder encoder,CurrentUser current,ObjectMapper json){
        this.users=users;this.userMapper=userMapper;this.tickets=tickets;this.audits=audits;this.revocations=revocations;this.encoder=encoder;this.current=current;this.json=json;
    }
    public UserStore.User find(long id){var u=users.byId(id);if(u==null)throw new Api.Problem(HttpStatus.NOT_FOUND,"USER_NOT_FOUND","用户不存在");return u;}
    @Transactional public UserStore.User register(String username,String name,String password){return create(username,name,password,"UPLOADER",false,null);}
    @Transactional public UserStore.User create(String username,String name,String password,String role,boolean force,Long actor){
        if(actor!=null)checkActor(current.admin());
        username=Fields.username(username);name=Fields.display(name);password=Fields.password(password,actor==null?"password":"initialPassword");
        if(!"UPLOADER".equals(role)&&!"REVIEWER".equals(role))throw Fields.bad("role","INVALID_FORMAT");
        try{long id=users.insert(username,name,encoder.encode(password),role,force);audit(actor,id,actor==null?"USER_REGISTERED":"USER_CREATED","SUCCESS",null);return find(id);}
        catch(DuplicateKeyException e){throw Api.conflict("USERNAME_TAKEN","用户名已存在");}
    }
    @Transactional public UserStore.User rename(String name,Integer version){
        var actor=current.require();int expected=Fields.version(version);String normalized=Fields.display(name);
        if(users.updateName(actor.id(),expected,normalized)==0)throw Api.conflict("VERSION_CONFLICT","版本已变化");
        auditChange(actor.id(),actor.id(),"PROFILE_UPDATED",null,"displayName",actor.displayName(),normalized);return find(actor.id());
    }
    @Transactional public UserStore.User role(long id,String role,Integer version,String reason){
        var actor=current.admin();checkActor(actor);int expected=Fields.version(version);reason=Fields.reason(reason);
        if(!"UPLOADER".equals(role)&&!"REVIEWER".equals(role))throw Fields.bad("role","INVALID_FORMAT");
        var target=target(id,expected);
        if(target.role().equals(role)){audit(actor.id(),id,"USER_ROLE_CHANGED","NO_CHANGE",reason);return target;}
        users.updateRole(id,expected,role);revoke(id,target.authVersion()+1);auditChange(actor.id(),id,"USER_ROLE_CHANGED",reason,"role",target.role(),role);return find(id);
    }
    @Transactional public UserStore.User status(long id,String status,Integer version,String reason){
        var actor=current.admin();checkActor(actor);int expected=Fields.version(version);reason=Fields.reason(reason);
        if(!"ACTIVE".equals(status)&&!"DISABLED".equals(status))throw Fields.bad("status","INVALID_FORMAT");
        var target=target(id,expected);
        if(target.status().equals(status)){audit(actor.id(),id,"USER_STATUS_CHANGED","NO_CHANGE",reason);return target;}
        users.updateStatus(id,expected,status);if(status.equals("DISABLED"))tickets.revokeAll(id);
        revoke(id,target.authVersion()+1);auditChange(actor.id(),id,"USER_STATUS_CHANGED",reason,"status",target.status(),status);return find(id);
    }
    @Transactional public void changePassword(String old,String next,Integer version){
        var actor=current.require();Fields.currentPassword(old);Fields.password(next,"newPassword");int expected=Fields.version(version);
        var locked=users.lock(actor.id());
        if(locked==null||!locked.status().equals("ACTIVE")||locked.authVersion()!=actor.authVersion())throw new Api.Problem(HttpStatus.UNAUTHORIZED,"SESSION_INVALID","登录已失效");
        if(locked.version()!=expected)throw Api.conflict("VERSION_CONFLICT","版本已变化");
        if(!encoder.matches(old,locked.passwordHash()))throw Api.forbidden("CURRENT_PASSWORD_INCORRECT","当前密码错误");
        if(encoder.matches(next,locked.passwordHash()))throw Api.bad("PASSWORD_UNCHANGED","新密码不能与当前密码相同");
        users.changePassword(actor.id(),expected,encoder.encode(next));tickets.revokeAll(actor.id());revoke(actor.id(),locked.authVersion()+1);audit(actor.id(),actor.id(),"PASSWORD_CHANGED","SUCCESS",null);
    }
    @Transactional public Map<String,Object> ticket(long id,Integer version,String reason){
        var actor=current.admin();checkActor(actor);int expected=Fields.version(version);reason=Fields.reason(reason);var target=target(id,expected);
        if(!target.status().equals("ACTIVE"))throw Api.conflict("ACCOUNT_DISABLED","账号已禁用");
        byte[] bytes=new byte[32];random.nextBytes(bytes);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.revokeAll(id);tickets.issue(id,sha(token),actor.id());users.incrementVersion(id);audit(actor.id(),id,"RESET_TICKET_ISSUED","SUCCESS",reason);
        return Map.of("resetToken",token,"expiresAt",Instant.now().plusSeconds(1800),"userVersion",expected+1);
    }
    @Transactional public void reset(String token,String next){
        if(token==null||!token.matches("[A-Za-z0-9_-]{43}"))throw Api.bad("RESET_TOKEN_INVALID","重置票据不可用");
        Fields.password(next,"newPassword");var found=tickets.byHash(sha(token));if(found==null)throw Api.bad("RESET_TOKEN_INVALID","重置票据不可用");
        var user=users.lock(found.userId);var active=tickets.activeLocked(found.id);
        if(active==null)throw Api.bad("RESET_TOKEN_INVALID","重置票据不可用");
        if(user==null||!user.status().equals("ACTIVE"))throw Api.conflict("ACCOUNT_DISABLED","账号已禁用");
        if(encoder.matches(next,user.passwordHash()))throw Api.bad("PASSWORD_UNCHANGED","新密码不能与当前密码相同");
        users.changePassword(user.id(),user.version(),encoder.encode(next));tickets.consume(found.id);tickets.revokeExcept(user.id(),found.id);
        revoke(user.id(),user.authVersion()+1);audit(null,user.id(),"PASSWORD_RESET","SUCCESS",null);
    }
    private UserStore.User target(long id,int version){var user=users.lock(id);if(user==null)throw new Api.Problem(HttpStatus.NOT_FOUND,"USER_NOT_FOUND","用户不存在");if(user.role().equals("ADMIN"))throw Api.forbidden("ADMIN_TARGET_PROTECTED","不能修改管理员账号");if(user.version()!=version)throw Api.conflict("VERSION_CONFLICT","版本已变化");return user;}
    private void checkActor(UserStore.User actor){var locked=users.lock(actor.id());if(locked==null||!locked.status().equals("ACTIVE")||!locked.role().equals("ADMIN")||locked.authVersion()!=actor.authVersion())throw Api.forbidden("ACCESS_DENIED","没有权限");}
    public void audit(Long actor,Long target,String action,String result,String reason){audits.insert(actor,target,action,result,null,reason,"{}",requestId());}
    public void auditLoginFailure(Long target,String reason){audits.insert(null,target,"LOGIN","FAILURE",reason,null,"{}",requestId());}
    private void auditChange(Long actor,Long target,String action,String reason,String field,String before,String after){
        try{audits.insert(actor,target,action,"SUCCESS",null,reason,json.writeValueAsString(Map.of(field,Map.of("before",before,"after",after))),requestId());}
        catch(JsonProcessingException e){throw new IllegalStateException(e);}
    }
    private String requestId(){try{Object value=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest().getAttribute("requestId");if(value!=null)return value.toString();}catch(IllegalStateException ignored){}return UUID.randomUUID().toString();}
    private void revoke(long id,long version){revocations.insert(id,version);}
    private byte[] sha(String token){try{return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));}catch(Exception e){throw new IllegalStateException(e);}}
}
