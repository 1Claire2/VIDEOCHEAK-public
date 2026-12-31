package com.videocheak;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.mybatis.spring.annotation.MapperScan({"com.videocheak.user","com.videocheak.media","com.videocheak.review","com.videocheak.analysis","com.videocheak.agent","com.videocheak.human"})
public class ServerApplication {
    public static void main(String[] args) { SpringApplication.run(ServerApplication.class, args); }
}
