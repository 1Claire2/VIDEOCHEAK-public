package com.videocheak.common;

import com.videocheak.user.Fields;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class QueryFieldGuard implements WebMvcConfigurer {
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler) {
                String path=req.getRequestURI();
                Set<String> allowed=path.equals("/api/v1/admin/users")&&req.getMethod().equals("GET")?Set.of("page","pageSize","username","role","status"):
                    path.equals("/api/v1/admin/audit-logs")?Set.of("page","pageSize","actorUserId","targetUserId","action","result","from","to"):
                    path.equals("/api/v1/videos")&&req.getMethod().equals("GET")?Set.of("page","pageSize","status"):
                    path.equals("/api/v1/review-tasks")&&req.getMethod().equals("GET")?Set.of("page","pageSize","status","videoId"):
                    path.equals("/api/v1/human-review-cases")&&req.getMethod().equals("GET")?Set.of("queue","page","pageSize"):
                    path.equals("/api/v1/human-review-assignments/mine")&&req.getMethod().equals("GET")?Set.of("status","page","pageSize"):
                    path.equals("/api/v1/notifications")&&req.getMethod().equals("GET")?Set.of("page","pageSize"):
                    path.equals("/api/v1/admin/human-review-faults")&&req.getMethod().equals("GET")?Set.of("page","pageSize"):
                    path.matches("/api/v1/analysis-tasks/[^/]+/candidates")&&req.getMethod().equals("GET")?Set.of("page","pageSize","type"):
                    path.matches("/api/v1/analysis-tasks/[^/]+/context")&&req.getMethod().equals("GET")?Set.of("startMs","endMs"):
                    path.matches("/api/v1/agent-reviews/[^/]+/assessments")&&req.getMethod().equals("GET")?Set.of("page","pageSize","recommendation"):
                    path.matches("/api/v1/admin/agent-reviews/[^/]+/trace")&&req.getMethod().equals("GET")?Set.of("page","pageSize"):Set.of();
                for(String key:req.getParameterMap().keySet())if(!allowed.contains(key))throw Fields.bad();
                return true;
            }
        }).addPathPatterns("/api/v1/**");
    }
}
