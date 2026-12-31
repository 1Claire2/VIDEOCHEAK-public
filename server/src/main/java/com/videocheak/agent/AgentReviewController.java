package com.videocheak.agent;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class AgentReviewController {
    private final AgentReviewService service;
    private final CurrentUser current;

    public AgentReviewController(AgentReviewService service,
                                 CurrentUser current) {
        this.service = service;
        this.current = current;
    }

    @GetMapping("/agent-reviews/{id}")
    public Api.Body summary(@PathVariable long id, HttpServletRequest request) {
        requireReviewer();
        return ok(service.summary(id), request);
    }

    @GetMapping("/agent-reviews/{id}/assessments")
    public Api.Body assessments(@PathVariable long id,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String recommendation,
            HttpServletRequest request) {
        requireReviewer();
        return ok(service.assessments(id, page, pageSize,
                recommendation), request);
    }

    @GetMapping("/agent-reviews/{id}/assessments/{candidateId}")
    public Api.Body assessment(@PathVariable long id,
            @PathVariable long candidateId, HttpServletRequest request) {
        requireReviewer();
        return ok(service.assessment(id, candidateId), request);
    }

    @GetMapping("/agent-reviews/{id}/report")
    public Api.Body report(@PathVariable long id, HttpServletRequest request) {
        requireReviewer();
        return ok(service.report(id), request);
    }

    @GetMapping("/agent-reviews/{id}/rescans/{rescanId}")
    public Api.Body rescan(@PathVariable long id, @PathVariable long rescanId,
            HttpServletRequest request) {
        requireReviewer();
        return ok(service.rescanDetail(id, rescanId), request);
    }

    @GetMapping("/admin/agent-reviews/{id}/trace")
    public Api.Body trace(@PathVariable long id,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        current.admin();
        return ok(service.trace(id, page, pageSize), request);
    }

    private void requireReviewer() {
        String role = current.require().role();
        if (!"REVIEWER".equals(role) && !"ADMIN".equals(role)) {
            throw new Api.Problem(org.springframework.http.HttpStatus.NOT_FOUND,
                    "AGENT_REVIEW_NOT_FOUND", "资源不存在");
        }
    }

    private Api.Body ok(Object data, HttpServletRequest request) {
        return Api.ok(data, RequestIdFilter.id(request));
    }
}
