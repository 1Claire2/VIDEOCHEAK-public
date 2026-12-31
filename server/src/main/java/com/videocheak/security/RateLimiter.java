package com.videocheak.security;

import com.videocheak.common.Api;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class RateLimiter {
    private static final DefaultRedisScript<Long> SCRIPT=new DefaultRedisScript<>("local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('PEXPIRE',KEYS[1],ARGV[1]) end; return n",Long.class);
    private final StringRedisTemplate redis;
    public RateLimiter(StringRedisTemplate redis){this.redis=redis;}
    public void check(String key,int limit,Duration window){
        try {String redisKey="rate:"+key;Long count=redis.execute(SCRIPT,List.of(redisKey),String.valueOf(window.toMillis()));if(count==null)throw new IllegalStateException();if(count>limit){Long ttl=redis.getExpire(redisKey,java.util.concurrent.TimeUnit.SECONDS);throw new RateLimited(ttl==null||ttl<1?1:ttl);}}
        catch(Api.Problem e){throw e;}catch(Exception e){throw new Api.Problem(HttpStatus.SERVICE_UNAVAILABLE,"DEPENDENCY_UNAVAILABLE","服务暂不可用");}
    }
    public void clear(String key){try{redis.delete("rate:"+key);}catch(Exception ignored){}}
    public void byIp(HttpServletRequest req,String operation,int limit,Duration window){check(operation+":"+req.getRemoteAddr(),limit,window);}
    public static class RateLimited extends Api.Problem {
        public final long retryAfterSeconds;
        public RateLimited(long retryAfterSeconds){super(HttpStatus.TOO_MANY_REQUESTS,"RATE_LIMITED","请求过于频繁");this.retryAfterSeconds=retryAfterSeconds;}
    }
}
