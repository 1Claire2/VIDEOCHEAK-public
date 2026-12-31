package com.videocheak.security;

import com.videocheak.common.Api;
import com.videocheak.user.UserStore;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class CurrentUser {
    private final UserStore store;
    public CurrentUser(UserStore store){this.store=store;}
    public UserStore.User require(){
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null || !(auth.getPrincipal() instanceof SecurityConfig.SessionUser u)) throw new Api.Problem(HttpStatus.UNAUTHORIZED,"AUTH_REQUIRED","请先登录");
        var user=store.byId(u.id());
        if(user==null || !user.status().equals("ACTIVE") || user.authVersion()!=u.authVersion()) throw new Api.Problem(HttpStatus.UNAUTHORIZED,"SESSION_INVALID","登录已失效");
        return user;
    }
    public UserStore.User admin(){var u=require();if(!u.role().equals("ADMIN")) throw Api.forbidden("ACCESS_DENIED","没有权限");return u;}
}
