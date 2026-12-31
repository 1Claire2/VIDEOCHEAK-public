package com.videocheak.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.user.UserStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class SecurityConfig {
    @Bean PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }
    @Bean org.springframework.security.core.userdetails.UserDetailsService disabledDefaultUsers() {
        return username -> { throw new org.springframework.security.core.userdetails.UsernameNotFoundException("Use JSON login endpoint"); };
    }
    @Bean CsrfTokenRepository csrfRepository() { var r=new HttpSessionCsrfTokenRepository();r.setHeaderName("X-CSRF-TOKEN");return r; }
    @Bean SecurityFilterChain chain(HttpSecurity http, UserStore users, ObjectMapper mapper, CsrfTokenRepository csrfRepository,@org.springframework.beans.factory.annotation.Value("${app.session-absolute-hours:12}") long absoluteHours) throws Exception {
        http.formLogin(x->x.disable()).httpBasic(x->x.disable());
        http.csrf(c->c.csrfTokenRepository(csrfRepository).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()));
        http.exceptionHandling(e->e.authenticationEntryPoint((req,res,x)->write(mapper,req,res,401,"AUTH_REQUIRED","请先登录")).accessDeniedHandler((req,res,x)->{if(x instanceof CsrfException)write(mapper,req,res,403,"CSRF_INVALID","CSRF 无效");else write(mapper,req,res,403,"ACCESS_DENIED","没有权限");}));
        http.authorizeHttpRequests(a->a.requestMatchers("/review-workbench","/api/v1/auth/csrf","/api/v1/auth/register","/api/v1/auth/login","/api/v1/auth/password-resets","/api/v1/public/videos/*/playback-url").permitAll().requestMatchers("/api/v1/**").authenticated().anyRequest().denyAll());
        http.addFilterAfter(new SessionValidationFilter(users,mapper,absoluteHours),SecurityContextHolderFilter.class);
        http.addFilterBefore(new ProtectedEndpointFilter(mapper),org.springframework.security.web.csrf.CsrfFilter.class);
        return http.build();
    }
    private static void write(ObjectMapper mapper,HttpServletRequest req,HttpServletResponse res,int status,String code,String message) throws IOException {
        res.setStatus(status);res.setContentType("application/json;charset=UTF-8");res.getWriter().write(mapper.writeValueAsString(Api.error(code,message,List.of(),RequestIdFilter.id(req))));
    }
    static class SessionValidationFilter extends OncePerRequestFilter {
        private final UserStore users; private final ObjectMapper mapper;private final long absoluteHours;
        SessionValidationFilter(UserStore users,ObjectMapper mapper,long absoluteHours){this.users=users;this.mapper=mapper;this.absoluteHours=absoluteHours;}
        @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,jakarta.servlet.FilterChain chain) throws jakarta.servlet.ServletException,IOException {
            var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if(auth!=null && auth.isAuthenticated() && auth.getPrincipal() instanceof SessionUser principal) {
                try {
                    var user=users.byId(principal.id());
                    if(user==null || !user.status().equals("ACTIVE") || user.authVersion()!=principal.authVersion() || java.time.Instant.now().isAfter(principal.loginAt().plus(java.time.Duration.ofHours(absoluteHours)))) {
                        req.getSession().invalidate();org.springframework.security.core.context.SecurityContextHolder.clearContext();
                        if(ProtectedEndpointFilter.publicEndpoint(req.getRequestURI())){chain.doFilter(req,res);return;}
                        write(mapper,req,res,401,"SESSION_INVALID","登录已失效");return;
                    }
                    if(user.mustChangePassword() && !allowedDuringPasswordChange(req)) {write(mapper,req,res,403,"PASSWORD_CHANGE_REQUIRED","请先修改密码");return;}
                    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of(new SimpleGrantedAuthority("ROLE_"+user.role()))));
                } catch(org.springframework.dao.DataAccessException e) {write(mapper,req,res,503,"DEPENDENCY_UNAVAILABLE","服务暂不可用");return;}
            }
            chain.doFilter(req,res);
        }
        private boolean allowedDuringPasswordChange(HttpServletRequest req){String p=req.getRequestURI();return p.equals("/api/v1/auth/csrf")||p.equals("/api/v1/users/me")||p.equals("/api/v1/users/me/password")||p.equals("/api/v1/auth/logout");}
    }
    static class ProtectedEndpointFilter extends OncePerRequestFilter {
        private final ObjectMapper mapper;
        ProtectedEndpointFilter(ObjectMapper mapper){this.mapper=mapper;}
        static boolean publicEndpoint(String path){return path.equals("/api/v1/auth/csrf")||path.equals("/api/v1/auth/register")||path.equals("/api/v1/auth/login")||path.equals("/api/v1/auth/password-resets")||path.matches("/api/v1/public/videos/[^/]+/playback-url");}
        @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,jakarta.servlet.FilterChain chain) throws jakarta.servlet.ServletException,IOException {
            if(req.getRequestURI().startsWith("/api/v1/")&&!publicEndpoint(req.getRequestURI())){
                var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
                if(auth==null||!(auth.getPrincipal() instanceof SessionUser)){write(mapper,req,res,401,"AUTH_REQUIRED","请先登录");return;}
            }
            chain.doFilter(req,res);
        }
    }
    public record SessionUser(long id,long authVersion,java.time.Instant loginAt) implements java.io.Serializable,java.security.Principal {
        @Override public String getName(){return String.valueOf(id);}
    }
}
