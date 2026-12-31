package com.videocheak.user;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import com.videocheak.security.SecurityConfig;
import com.videocheak.security.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class IdentityController {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(IdentityController.class);
    private final UserStore store;private final UserService service;private final CurrentUser current;private final PasswordEncoder encoder;private final CsrfTokenRepository csrf;private final RateLimiter limiter;private final AuditService auditService;private final long absoluteHours;private final java.time.Duration idleTimeout;
    public IdentityController(UserStore store,UserService service,CurrentUser current,PasswordEncoder encoder,CsrfTokenRepository csrf,RateLimiter limiter,AuditService auditService,@org.springframework.beans.factory.annotation.Value("${app.session-absolute-hours:12}") long absoluteHours,@org.springframework.beans.factory.annotation.Value("${server.servlet.session.timeout:30m}") java.time.Duration idleTimeout){this.store=store;this.service=service;this.current=current;this.encoder=encoder;this.csrf=csrf;this.limiter=limiter;this.auditService=auditService;this.absoluteHours=absoluteHours;this.idleTimeout=idleTimeout;}
    private Api.Body ok(Object data,HttpServletRequest req){return Api.ok(data,RequestIdFilter.id(req));}
    private void anonymous(){var a=SecurityContextHolder.getContext().getAuthentication();if(a!=null&&a.getPrincipal() instanceof SecurityConfig.SessionUser)throw Api.conflict("SESSION_ALREADY_AUTHENTICATED","请先退出当前账号");var req=((org.springframework.web.context.request.ServletRequestAttributes)org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes()).getRequest();if(req.getRequestURI().endsWith("/auth/login"))limiter.byIp(req,"login",30,Duration.ofMinutes(1));if(req.getRequestURI().endsWith("/auth/password-resets"))limiter.byIp(req,"reset",10,Duration.ofMinutes(15));}
    public record Register(String username,String displayName,String password){}
    public record Login(String username,String password){}
    public record Name(String displayName,Integer version){}
    public record ChangePassword(String currentPassword,String newPassword,Integer version){}
    public record Create(String username,String displayName,String role,String initialPassword){}
    public record Role(String role,Integer version,String reason){}
    public record Status(String status,Integer version,String reason){}
    public record Ticket(Integer version,String reason){}
    public record Reset(String resetToken,String newPassword){}
    @GetMapping("/auth/csrf") public Api.Body csrf(HttpServletRequest req,HttpServletResponse res){limiter.byIp(req,"csrf",60,Duration.ofMinutes(1));CsrfToken token=(CsrfToken)req.getAttribute(CsrfToken.class.getName());if(token==null){token=csrf.generateToken(req);csrf.saveToken(token,req,res);}return ok(Map.of("headerName","X-CSRF-TOKEN","token",token.getToken()),req);}
    @PostMapping("/auth/register") public ResponseEntity<Api.Body> register(@RequestBody Register body,HttpServletRequest req){anonymous();limiter.byIp(req,"register",10,Duration.ofHours(1));return ResponseEntity.status(201).body(ok(service.register(body.username(),body.displayName(),body.password()).view(),req));}
    @PostMapping("/auth/login")
    public Api.Body login(@RequestBody Login body,HttpServletRequest req,HttpServletResponse res){
        anonymous();
        String name=Fields.username(body.username());
        Fields.currentPassword(body.password());
        var user=store.byName(name);
        String dummy="{bcrypt}$2a$10$5jGPpavVRwVBxi35vZCHvO9kaf9SNN3pM8x8eQrbkySqe9f7nMmGi";
        boolean valid=encoder.matches(body.password(),user==null?dummy:user.passwordHash());
        if(user==null||!valid||!user.status().equals("ACTIVE")){
            try{service.auditLoginFailure(user==null?null:user.id(),user==null?"UNKNOWN_ACCOUNT":!valid?"BAD_PASSWORD":"DISABLED_ACCOUNT");}catch(Exception ignored){log.warn("Failed to persist login failure audit");}
            limiter.check("login-name-fail:"+name,10,Duration.ofMinutes(15));
            throw new Api.Problem(HttpStatus.UNAUTHORIZED,"AUTH_INVALID_CREDENTIALS","账号或密码错误，或账号不可用");
        }
        limiter.clear("login-name-fail:"+name);
        store.lastLogin(user.id());
        req.getSession(true);
        req.changeSessionId();
        csrf.saveToken(null,req,res);
        var principal=new SecurityConfig.SessionUser(user.id(),user.authVersion(),Instant.now());
        var authentication=new UsernamePasswordAuthenticationToken(principal,null,List.of(new SimpleGrantedAuthority("ROLE_"+user.role())));
        SecurityContext ctx=SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(authentication);
        SecurityContextHolder.setContext(ctx);
        req.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,ctx);
        try{service.audit(user.id(),user.id(),"LOGIN","SUCCESS",null);}catch(Exception ignored){log.warn("Failed to persist login success audit");}
        return ok(Map.of("user",store.byId(user.id()).view(),"sessionIdleTimeoutSeconds",idleTimeout.toSeconds(),"sessionAbsoluteExpiresAt",principal.loginAt().plus(java.time.Duration.ofHours(absoluteHours))),req);
    }
    @PostMapping("/auth/logout") public Api.Body logout(HttpServletRequest req){var u=current.require();req.getSession().invalidate();SecurityContextHolder.clearContext();try{service.audit(u.id(),u.id(),"LOGOUT","SUCCESS",null);}catch(Exception ignored){log.warn("Failed to persist logout audit");}return ok(Map.of("loggedOut",true),req);}
    @GetMapping("/users/me") public Api.Body me(HttpServletRequest req){return ok(current.require().view(),req);}
    @PatchMapping("/users/me") public Api.Body name(@RequestBody Name b,HttpServletRequest req){return ok(service.rename(b.displayName(),b.version()).view(),req);}
    @PostMapping("/users/me/password") public Api.Body password(@RequestBody ChangePassword b,HttpServletRequest req){var u=current.require();limiter.check("change-password:"+u.id(),5,Duration.ofMinutes(15));service.changePassword(b.currentPassword(),b.newPassword(),b.version());req.getSession().invalidate();SecurityContextHolder.clearContext();return ok(Map.of("passwordChanged",true,"reauthenticationRequired",true),req);}
    @PostMapping("/admin/users") public ResponseEntity<Api.Body> create(@RequestBody Create b,HttpServletRequest req){var a=current.admin();return ResponseEntity.status(201).body(ok(service.create(b.username(),b.displayName(),b.initialPassword(),b.role(),true,a.id()).view(),req));}
    @GetMapping("/admin/users") public Api.Body users(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String username,@RequestParam(required=false) String role,@RequestParam(required=false) String status,HttpServletRequest req){current.admin();if(page<1||page>10000||pageSize<1||pageSize>100)throw Fields.bad();if(username!=null)username=Fields.username(username);if(role!=null&&!List.of("UPLOADER","REVIEWER","ADMIN").contains(role))throw Fields.bad();if(status!=null&&!List.of("ACTIVE","DISABLED").contains(status))throw Fields.bad();return ok(Map.of("items",store.page((page-1)*pageSize,pageSize,username,role,status).stream().map(UserStore.User::view).toList(),"page",page,"pageSize",pageSize,"total",store.count(username,role,status)),req);}
    @GetMapping("/admin/users/{id}") public Api.Body user(@PathVariable String id,HttpServletRequest req){current.admin();return ok(service.find(Fields.id(id)).view(),req);}
    @PatchMapping("/admin/users/{id}/role") public Api.Body role(@PathVariable String id,@RequestBody Role b,HttpServletRequest req){current.admin();return ok(service.role(Fields.id(id),b.role(),b.version(),b.reason()).view(),req);}
    @PatchMapping("/admin/users/{id}/status") public Api.Body status(@PathVariable String id,@RequestBody Status b,HttpServletRequest req){current.admin();return ok(service.status(Fields.id(id),b.status(),b.version(),b.reason()).view(),req);}
    @PostMapping("/admin/users/{id}/password-reset-tickets") public ResponseEntity<Api.Body> ticket(@PathVariable String id,@RequestBody Ticket b,HttpServletRequest req){var admin=current.admin();long target=Fields.id(id);limiter.check("issue-ticket-admin:"+admin.id(),20,Duration.ofHours(1));limiter.check("issue-ticket-user:"+target,3,Duration.ofHours(1));return ResponseEntity.status(201).body(ok(service.ticket(target,b.version(),b.reason()),req));}
    @PostMapping("/auth/password-resets") public Api.Body reset(@RequestBody Reset b,HttpServletRequest req){anonymous();service.reset(b.resetToken(),b.newPassword());return ok(Map.of("passwordReset",true,"reauthenticationRequired",true),req);}
    @GetMapping("/admin/audit-logs") public Api.Body audit(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String actorUserId,@RequestParam(required=false) String targetUserId,@RequestParam(required=false) String action,@RequestParam(required=false) String result,@RequestParam(required=false) String from,@RequestParam(required=false) String to,HttpServletRequest req){current.admin();return ok(auditService.page(page,pageSize,actorUserId,targetUserId,action,result,from,to),req);}
}
