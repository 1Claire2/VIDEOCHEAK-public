package com.videocheak.user;

import com.videocheak.common.Api;
import com.videocheak.security.SecurityConfig;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FailureAuditRecorder {
    private final AuditMapper mapper;
    public FailureAuditRecorder(AuditMapper mapper){this.mapper=mapper;}
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void record(HttpServletRequest request,Api.Problem problem){
        String action=action(request);
        if(action==null||problem.code.equals("VALIDATION_FAILED"))return;
        var auth=SecurityContextHolder.getContext().getAuthentication();
        Long actor=auth!=null&&auth.getPrincipal() instanceof SecurityConfig.SessionUser user?user.id():null;
        Long target=target(request.getRequestURI(),actor);
        mapper.insert(actor,target,action,"FAILURE",problem.code,null,"{}",String.valueOf(request.getAttribute("requestId")));
    }
    private String action(HttpServletRequest req){
        String path=req.getRequestURI(),method=req.getMethod();
        if(path.equals("/api/v1/auth/register")&&method.equals("POST"))return "USER_REGISTERED";
        if(path.equals("/api/v1/users/me")&&method.equals("PATCH"))return "PROFILE_UPDATED";
        if(path.equals("/api/v1/users/me/password")&&method.equals("POST"))return "PASSWORD_CHANGED";
        if(path.equals("/api/v1/admin/users")&&method.equals("POST"))return "USER_CREATED";
        if(path.matches("/api/v1/admin/users/[0-9]+/role")&&method.equals("PATCH"))return "USER_ROLE_CHANGED";
        if(path.matches("/api/v1/admin/users/[0-9]+/status")&&method.equals("PATCH"))return "USER_STATUS_CHANGED";
        if(path.matches("/api/v1/admin/users/[0-9]+/password-reset-tickets")&&method.equals("POST"))return "RESET_TICKET_ISSUED";
        if(path.equals("/api/v1/auth/password-resets")&&method.equals("POST"))return "PASSWORD_RESET";
        return null;
    }
    private Long target(String path,Long actor){
        if(path.startsWith("/api/v1/users/me"))return actor;
        if(path.startsWith("/api/v1/admin/users/")){
            String[] parts=path.split("/");
            try{return Long.parseLong(parts[5]);}catch(Exception ignored){}
        }
        return null;
    }
}
