package com.videocheak.user;

import com.videocheak.security.SecurityConfig;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Component;

@Component
public class RevocationWorker {
    private final RevocationMapper mapper;private final FindByIndexNameSessionRepository<? extends Session> sessions;
    public RevocationWorker(RevocationMapper mapper,FindByIndexNameSessionRepository<? extends Session> sessions){this.mapper=mapper;this.sessions=sessions;}
    @Scheduled(fixedDelay=15000)
    public void run(){
        for(var event:mapper.pending()){
            try{
                var byUser=sessions.findByPrincipalName(String.valueOf(event.userId));
                for(var session:byUser.entrySet()){
                    Object stored=session.getValue().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                    if(stored instanceof SecurityContext ctx && ctx.getAuthentication()!=null && ctx.getAuthentication().getPrincipal() instanceof SecurityConfig.SessionUser principal && principal.authVersion()<event.newAuthVersion)sessions.deleteById(session.getKey());
                }
                mapper.done(event.id);
            }catch(Exception e){mapper.retry(event.id);}
        }
    }
}
