package com.videocheak.review;

import com.videocheak.ServerApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** Test helper: hold a real service claim in a separate JVM until killed. */
public final class BackendCrashClaimChild {
    private BackendCrashClaimChild() { }

    public static void main(String[] args) throws Exception {
        long taskId = Long.parseLong(args[0]);
        try (ConfigurableApplicationContext context = SpringApplication.run(
                ServerApplication.class, "--server.port=0",
                "--app.scheduling.enabled=false",
                "--spring.rabbitmq.listener.simple.auto-startup=false")) {
            ReviewTaskService service = context.getBean(ReviewTaskService.class);
            String token = service.claim(taskId, 0, 0);
            if (token == null) throw new IllegalStateException("claim rejected");
            System.out.println("BACKEND_CRASH_CLAIMED:" + token);
            System.out.flush();
            Thread.sleep(60000);
        }
    }
}
