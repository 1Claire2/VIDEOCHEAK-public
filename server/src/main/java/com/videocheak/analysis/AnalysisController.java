package com.videocheak.analysis;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/analysis-tasks")
public class AnalysisController {
    private final AnalysisService service;
    private final CurrentUser current;

    public AnalysisController(AnalysisService service, CurrentUser current) {
        this.service = service;
        this.current = current;
    }

    @GetMapping("/{analysisTaskId}")
    public Api.Body task(@PathVariable long analysisTaskId,
                         HttpServletRequest request) {
        requireReviewer();
        return ok(service.task(analysisTaskId), request);
    }

    @GetMapping("/{analysisTaskId}/candidates")
    public Api.Body candidates(@PathVariable long analysisTaskId,
                               @RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int pageSize,
                               @RequestParam(required = false) String type,
                               HttpServletRequest request) {
        requireReviewer();
        return ok(service.candidates(analysisTaskId, page, pageSize, type), request);
    }

    @GetMapping("/{analysisTaskId}/candidates/{candidateId}")
    public Api.Body candidate(@PathVariable long analysisTaskId,
                              @PathVariable long candidateId,
                              HttpServletRequest request) {
        requireReviewer();
        return ok(service.candidate(analysisTaskId, candidateId), request);
    }

    @GetMapping("/{analysisTaskId}/coverage")
    public Api.Body coverage(@PathVariable long analysisTaskId,
                             HttpServletRequest request) {
        requireReviewer();
        return ok(service.coverage(analysisTaskId), request);
    }

    @GetMapping("/{analysisTaskId}/context")
    public Api.Body context(@PathVariable long analysisTaskId,
                            @RequestParam long startMs,
                            @RequestParam long endMs,
                            HttpServletRequest request) {
        requireReviewer();
        return ok(service.context(analysisTaskId, startMs, endMs), request);
    }

    @GetMapping("/{analysisTaskId}/evidence/{evidenceId}/url")
    public Api.Body evidenceUrl(@PathVariable long analysisTaskId,
                                @PathVariable long evidenceId,
                                HttpServletRequest request) {
        requireReviewer();
        return ok(service.evidenceUrl(analysisTaskId, evidenceId), request);
    }

    private void requireReviewer() {
        String role = current.require().role();
        if (!"REVIEWER".equals(role) && !"ADMIN".equals(role)) {
            throw Api.forbidden("ACCESS_DENIED", "没有审核证据权限");
        }
    }

    private Api.Body ok(Map<String, Object> data, HttpServletRequest request) {
        return Api.ok(data, RequestIdFilter.id(request));
    }
}
