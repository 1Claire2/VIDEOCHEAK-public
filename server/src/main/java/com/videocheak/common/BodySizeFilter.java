package com.videocheak.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ReadListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class BodySizeFilter extends OncePerRequestFilter {
    private static final int LIMIT=16*1024;
    private final ObjectMapper mapper;
    public BodySizeFilter(ObjectMapper mapper){this.mapper=mapper;}
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws ServletException,IOException {
        if(!req.getRequestURI().startsWith("/api/v1/")||!(req.getMethod().equals("POST")||req.getMethod().equals("PATCH")||req.getMethod().equals("PUT"))){chain.doFilter(req,res);return;}
        if(req.getContentLengthLong()>LIMIT){reject(req,res);return;}
        byte[] content=req.getInputStream().readNBytes(LIMIT+1);
        if(content.length>LIMIT){reject(req,res);return;}
        chain.doFilter(new CachedRequest(req,content),res);
    }
    private void reject(HttpServletRequest req,HttpServletResponse res) throws IOException {
        res.setStatus(413);res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write(mapper.writeValueAsString(Api.error("PAYLOAD_TOO_LARGE","请求体过大",List.of(),RequestIdFilter.id(req))));
    }
    private static class CachedRequest extends HttpServletRequestWrapper {
        private final byte[] content;
        CachedRequest(HttpServletRequest request,byte[] content){super(request);this.content=content;}
        @Override public int getContentLength(){return content.length;}
        @Override public long getContentLengthLong(){return content.length;}
        @Override public ServletInputStream getInputStream(){
            ByteArrayInputStream source=new ByteArrayInputStream(content);
            return new ServletInputStream(){
                @Override public int read(){return source.read();}
                @Override public boolean isFinished(){return source.available()==0;}
                @Override public boolean isReady(){return true;}
                @Override public void setReadListener(ReadListener listener){throw new UnsupportedOperationException("Async body reading is not supported");}
            };
        }
        @Override public java.io.BufferedReader getReader(){return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(),java.nio.charset.StandardCharsets.UTF_8));}
    }
}
