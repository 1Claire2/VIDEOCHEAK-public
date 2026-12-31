package com.videocheak.human;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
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
public class HumanReviewController {
    private final HumanReviewService service;
    private final CurrentUser current;

    public HumanReviewController(HumanReviewService service, CurrentUser current) {
        this.service = service;
        this.current = current;
    }

    @GetMapping("/human-review-cases")
    public Api.Body queue(@RequestParam(defaultValue = "INITIAL") String queue,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        var user = reviewerOrAdmin();
        return ok(service.queue(queue, page, pageSize, user.id()), request);
    }

    @GetMapping("/human-review-assignments/mine")
    public Api.Body mine(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        var user = reviewer();
        return ok(service.mine(status, page, pageSize, user.id()), request);
    }

    @PostMapping("/human-review-cases/{caseId}/claim")
    public ResponseEntity<Api.Body> claim(@PathVariable long caseId,
            @RequestBody HumanReviewService.ClaimInput input,
            HttpServletRequest request) {
        var user = reviewer();
        var result = service.claim(caseId, user.id(), input);
        return ResponseEntity.status(result.created() ? 201 : 200)
                .body(ok(result.data(), request));
    }

    @PostMapping("/human-review-assignments/{assignmentId}/renew")
    public Api.Body renew(@PathVariable long assignmentId,
            @RequestBody HumanReviewService.RenewInput input,
            HttpServletRequest request) {
        var user = reviewer();
        return ok(service.renew(assignmentId, user.id(), input), request);
    }

    @PostMapping("/human-review-assignments/{assignmentId}/fault")
    public Api.Body reportFault(@PathVariable long assignmentId,
            @RequestBody HumanReviewService.FaultInput input,
            HttpServletRequest request) {
        var user = reviewer();
        return ok(service.reportFault(assignmentId, user.id(), input), request);
    }

    @GetMapping("/admin/human-review-faults")
    public Api.Body faults(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        current.admin();
        return ok(service.openFaults(page, pageSize), request);
    }

    @PostMapping("/admin/human-review-faults/{faultId}/resolve")
    public Api.Body resolveFault(@PathVariable long faultId,
            @RequestBody HumanReviewService.ResolveFaultInput input,
            HttpServletRequest request) {
        var admin = current.admin();
        return ok(service.resolveFault(faultId, admin.id(), input), request);
    }

    @GetMapping("/human-review-cases/{caseId}")
    public Api.Body detail(@PathVariable long caseId,
            HttpServletRequest request) {
        var user = reviewerOrAdmin();
        return ok(service.detail(caseId, user.id(),
                "ADMIN".equals(user.role())), request);
    }

    @GetMapping("/human-review-cases/{caseId}/prior-votes")
    public Api.Body priorVotes(@PathVariable long caseId,
            HttpServletRequest request) {
        var user = reviewerOrAdmin();
        return ok(service.priorVotes(caseId, user.id(),
                "ADMIN".equals(user.role())), request);
    }

    @PostMapping("/human-review-assignments/{assignmentId}/decision")
    public Api.Body decision(@PathVariable long assignmentId,
            @RequestBody HumanReviewService.Submission input,
            HttpServletRequest request) {
        var user = reviewer();
        return ok(service.submit(assignmentId, user.id(), input), request);
    }

    @GetMapping("/human-review-cases/{caseId}/result")
    public Api.Body result(@PathVariable long caseId,
            HttpServletRequest request) {
        reviewerOrAdmin();
        return ok(service.result(caseId), request);
    }

    @GetMapping("/videos/{videoId}/review-result")
    public Api.Body ownerResult(@PathVariable long videoId,
            HttpServletRequest request) {
        var user = current.require();
        if (!"UPLOADER".equals(user.role())) {
            throw Api.forbidden("ACCESS_DENIED", "没有上传者权限");
        }
        return ok(service.ownerResult(videoId, user.id()), request);
    }

    @GetMapping("/public/videos/{videoId}/playback-url")
    public Api.Body publicPlayback(@PathVariable long videoId,
            HttpServletRequest request) {
        return ok(service.publicPlayback(videoId), request);
    }

    @GetMapping("/notifications")
    public Api.Body notifications(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        var user = current.require();
        return ok(service.notifications(user.id(), page, pageSize), request);
    }

    private com.videocheak.user.UserStore.User reviewer() {
        var user = current.require();
        if (!"REVIEWER".equals(user.role())) {
            throw Api.forbidden("ACCESS_DENIED", "没有审核员权限");
        }
        return user;
    }

    private com.videocheak.user.UserStore.User reviewerOrAdmin() {
        var user = current.require();
        if (!"REVIEWER".equals(user.role())
                && !"ADMIN".equals(user.role())) {
            throw Api.forbidden("ACCESS_DENIED", "没有审核权限");
        }
        return user;
    }

    private static Api.Body ok(Object data, HttpServletRequest request) {
        return Api.ok(data, RequestIdFilter.id(request));
    }
}
