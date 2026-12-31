package com.videocheak.review;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class ReviewTaskController {
    private final ReviewTaskService tasks;
    private final CurrentUser current;

    public ReviewTaskController(ReviewTaskService tasks, CurrentUser current) {
        this.tasks = tasks;
        this.current = current;
    }

    @GetMapping("/videos/{videoId}/review-task")
    public ResponseEntity<Api.Body> byVideo(@PathVariable long videoId, HttpServletRequest request) {
        var user = current.require();
        if (!"UPLOADER".equals(user.role())) {
            throw Api.forbidden("ACCESS_DENIED", "没有上传者权限");
        }
        Map<String, Object> data = tasks.byVideo(videoId, user.id());
        HttpStatus status = "CREATING".equals(data.get("status")) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(ok(data, request));
    }

    @GetMapping("/review-tasks")
    public Api.Body page(@RequestParam(defaultValue = "1") int page,
                         @RequestParam(defaultValue = "20") int pageSize,
                         @RequestParam(required = false) String status,
                         @RequestParam(required = false) Long videoId,
                         HttpServletRequest request) {
        requireReviewerOrAdmin();
        return ok(tasks.page(page, pageSize, status, videoId), request);
    }

    @GetMapping("/review-tasks/{taskId}")
    public Api.Body detail(@PathVariable long taskId, HttpServletRequest request) {
        requireReviewerOrAdmin();
        return ok(tasks.detail(taskId), request);
    }

    public record Retry(String reason, Integer version) { }

    @PostMapping("/admin/review-tasks/{taskId}/retry")
    public ResponseEntity<Api.Body> retry(@PathVariable long taskId, @RequestBody Retry input,
                                           HttpServletRequest request) {
        var admin = current.admin();
        if (input == null || input.version() == null) {
            throw Api.bad("VALIDATION_FAILED", "重试参数无效");
        }
        Map<String, Object> data = tasks.manualRetry(taskId, input.version(), input.reason(), admin.id());
        return ResponseEntity.accepted().body(ok(data, request));
    }

    private void requireReviewerOrAdmin() {
        String role = current.require().role();
        if (!"REVIEWER".equals(role) && !"ADMIN".equals(role)) {
            throw Api.forbidden("ACCESS_DENIED", "没有审核任务权限");
        }
    }

    private Api.Body ok(Object data, HttpServletRequest request) {
        return Api.ok(data, RequestIdFilter.id(request));
    }
}
