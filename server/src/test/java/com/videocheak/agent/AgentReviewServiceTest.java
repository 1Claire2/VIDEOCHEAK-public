package com.videocheak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.analysis.AnalysisService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentReviewServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Object> candidate = Map.of(
            "candidateId", "11", "startMs", 1000L, "endMs", 2000L,
            "contextStartMs", 0L, "contextEndMs", 3000L,
            "evidenceIds", List.of("21"));

    @Test
    void acceptsGroundedViolation() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"VIOLATION","reason":"微信号与加V引导同时出现",
             "ruleIds":["AD_CONTACT","AD_CTA"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":null,
             "unresolvedQuestions":[]}
            """);
        AgentAssessmentRow result = AgentReviewService.validate(
                7, candidate, decision);
        assertEquals("VIOLATION", result.recommendation);
        assertEquals("[\"21\"]", result.evidenceIds);
    }

    @Test
    void rejectsInventedEvidence() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"VIOLATION","reason":"违规",
             "ruleIds":["AD_CONTACT"],"evidenceIds":["99"],
             "counterEvidenceIds":[],"exceptionConsidered":null,
             "unresolvedQuestions":[]}
            """);
        assertThrows(AgentReviewService.AgentFailureException.class,
                () -> AgentReviewService.validate(7, candidate, decision));
    }

    @Test
    void rejectsViolationWithoutProhibitiveRule() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"VIOLATION","reason":"违规",
             "ruleIds":["EX_SCENE"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":null,
             "unresolvedQuestions":[]}
            """);
        assertThrows(AgentReviewService.AgentFailureException.class,
                () -> AgentReviewService.validate(7, candidate, decision));
    }

    @Test
    void rejectsContextIdInCounterEvidence() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"防诈示例",
             "ruleIds":["EX_ANTIFRAUD"],"evidenceIds":["21"],
             "counterEvidenceIds":["869"],
             "exceptionConsidered":"反诈宣传","unresolvedQuestions":[]}
            """);
        assertThrows(AgentReviewService.AgentFailureException.class,
                () -> AgentReviewService.validate(7, candidate, decision));
    }

    @Test
    void acceptsGroundedAntifraudException() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"视频提醒不要添加陌生人微信",
             "ruleIds":["AD_CTA","EX_ANTIFRAUD"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":"防诈宣传",
             "unresolvedQuestions":[]}
            """);
        var result = AgentReviewService.validate(7, candidate, decision);
        assertEquals("ALLOW", result.recommendation);
    }

    @Test
    void keywordFalsePositiveNeedsNoExceptionToBeAllowed() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"电话一词出现在人物叙事中，无联系引导",
             "ruleIds":[],"evidenceIds":["21"],"counterEvidenceIds":[],
             "exceptionConsidered":null,"unresolvedQuestions":[]}
            """);

        var result = AgentReviewService.validate(7, candidate, decision);

        assertEquals("ALLOW", result.recommendation);
    }

    @Test
    void claimedExceptionStillNeedsExplanation() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"客观展示联系方式",
             "ruleIds":["AD_CONTACT","EX_SCENE"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":null,
             "unresolvedQuestions":[]}
            """);

        var result = AgentReviewService.validate(7, candidate, decision);

        assertEquals("REVIEW_REQUIRED", result.recommendation);
    }

    @Test
    void unansweredQuestionCannotBecomeAllow() throws Exception {
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"未发现完整联系方式",
             "ruleIds":[],"evidenceIds":["21"],"counterEvidenceIds":[],
             "exceptionConsidered":null,
             "unresolvedQuestions":["画面边缘是否有未识别的二维码？"]}
            """);

        var result = AgentReviewService.validate(7, candidate, decision);

        assertEquals("REVIEW_REQUIRED", result.recommendation);
    }

    @Test
    void visualSamplingIsAdvisoryButRealCoverageGapsBlockAllow() {
        var sampledText = Map.<String, Object>of("types", List.of("CONTACT"));
        var code = Map.<String, Object>of("types", List.of("CODE"));

        assertEquals(false, AgentReviewService.blocksAllow(
                List.of("MODEL_IMAGE_BUDGET_LIMITED"), sampledText));
        assertEquals(true, AgentReviewService.blocksAllow(
                List.of("MODEL_IMAGE_BUDGET_LIMITED"), code));
        assertEquals(true, AgentReviewService.blocksAllow(
                List.of("CONTEXT_TRUNCATED"), sampledText));
        assertEquals(true, AgentReviewService.blocksAllow(
                List.of("EVIDENCE_IMAGE_UNAVAILABLE"), sampledText));
    }

    @Test
    void sampledVisualExceptionStillRequiresHumanReview() {
        AgentAssessmentRow scene = new AgentAssessmentRow();
        scene.recommendation = "ALLOW";
        scene.reason = "店铺招牌属于客观场景";
        scene.exceptionConsidered = "客观场景展示";
        scene.unresolvedQuestions = "[]";

        AgentReviewService.applyEvidenceLimitations(scene,
                List.of("MODEL_IMAGE_BUDGET_LIMITED"),
                Map.of("types", List.of("CONTACT")));

        assertEquals("REVIEW_REQUIRED", scene.recommendation);
        assertEquals(true, scene.unresolvedQuestions.contains("画面证据"));
    }

    @Test
    void sampledKeywordFalsePositiveCanBeAllowed() {
        AgentAssessmentRow falsePositive = new AgentAssessmentRow();
        falsePositive.recommendation = "ALLOW";
        falsePositive.reason = "叙事中的电话一词";
        falsePositive.unresolvedQuestions = "[]";

        AgentReviewService.applyEvidenceLimitations(falsePositive,
                List.of("MODEL_IMAGE_BUDGET_LIMITED"),
                Map.of("types", List.of("CONTACT")));

        assertEquals("ALLOW", falsePositive.recommendation);
        assertEquals("[\"MODEL_IMAGE_BUDGET_LIMITED\"]",
                falsePositive.coverageLimitations);
    }

    @Test
    void publicServicePhoneDoesNotExemptSeparateExternalChannel() throws Exception {
        var external = Map.<String, Object>of(
                "candidateId", "11", "startMs", 1000L,
                "endMs", 2000L, "contextStartMs", 0L,
                "contextEndMs", 3000L,
                "types", List.of("EXTERNAL_CHANNEL"),
                "evidenceIds", List.of("21"));
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"官方 APP 且附近有 400 客服电话",
             "ruleIds":["AD_EXTERNAL_CHANNEL","EX_PUBLIC_SERVICE"],
             "evidenceIds":["21"],"counterEvidenceIds":[],
             "exceptionConsidered":"400 客服电话","unresolvedQuestions":[]}
            """);

        var result = AgentReviewService.validate(7, external, decision);

        assertEquals("REVIEW_REQUIRED", result.recommendation);
    }

    @Test
    void explicitSpokenWebsiteUploadCannotBeAllowedAsOfficialChannel()
            throws Exception {
        var outbound = Map.<String, Object>of(
                "candidateId", "11", "startMs", 1000L,
                "endMs", 2000L, "contextStartMs", 0L,
                "contextEndMs", 3000L,
                "types", List.of("EXTERNAL_CHANNEL"),
                "evidenceIds", List.of("21"),
                "evidence", List.of(Map.of("evidenceId", "21",
                        "source", "ASR", "rawText",
                        "您可以将视频上传到节目官网，也可以使用手机应用程序提交")));
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"官方自有渠道",
             "ruleIds":["AD_EXTERNAL_CHANNEL"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":"官方渠道",
             "unresolvedQuestions":[]}
            """);

        var result = AgentReviewService.validate(7, outbound, decision);

        assertEquals("VIOLATION", result.recommendation);
        assertEquals("[\"AD_EXTERNAL_CHANNEL\"]", result.ruleIds);
        assertEquals("[\"21\"]", result.evidenceIds);
    }

    @Test
    void antifraudWarningDoesNotTriggerOutboundPolicyGuard()
            throws Exception {
        var warning = Map.<String, Object>of(
                "candidateId", "11", "startMs", 1000L,
                "endMs", 2000L, "contextStartMs", 0L,
                "contextEndMs", 3000L,
                "types", List.of("EXTERNAL_CHANNEL"),
                "evidenceIds", List.of("21"),
                "evidence", List.of(Map.of("evidenceId", "21",
                        "source", "ASR", "rawText",
                        "提醒您不要把资料上传到陌生网站，谨防诈骗")));
        var decision = json.readTree("""
            {"recommendation":"ALLOW","reason":"防诈提醒",
             "ruleIds":["AD_EXTERNAL_CHANNEL","EX_ANTIFRAUD"],
             "evidenceIds":["21"],"counterEvidenceIds":[],
             "exceptionConsidered":"防诈提醒","unresolvedQuestions":[]}
            """);

        var result = AgentReviewService.validate(7, warning, decision);

        assertEquals("ALLOW", result.recommendation);
    }

    @Test
    void highConfidenceVisualWebsiteInvitationIsViolation()
            throws Exception {
        var outbound = visualCandidate(
                "更多资讯请关注example.org", 0.98);

        var result = AgentReviewService.validate(
                7, outbound, allowExternalChannel());

        assertEquals("VIOLATION", result.recommendation);
        assertEquals("[\"21\"]", result.evidenceIds);
        org.junit.jupiter.api.Assertions.assertTrue(
                result.reason.startsWith("画面文字明确引导"));
    }

    @Test
    void highConfidenceVisualAppDownloadIsViolation()
            throws Exception {
        var result = AgentReviewService.validate(7,
                visualCandidate("立即下载城市服务 APP 体验", 0.93),
                allowExternalChannel());

        assertEquals("VIOLATION", result.recommendation);
    }

    @Test
    void websiteDisplayOrUncertainOcrDoesNotForceViolation()
            throws Exception {
        var staticDisplay = AgentReviewService.validate(7,
                visualCandidate("example.org", 0.99),
                allowExternalChannel());
        var uncertainText = AgentReviewService.validate(7,
                visualCandidate("请访问example.org", 0.42),
                allowExternalChannel());

        assertEquals("ALLOW", staticDisplay.recommendation);
        assertEquals("ALLOW", uncertainText.recommendation);
    }

    @Test
    void visualAntifraudWarningDoesNotForceViolation()
            throws Exception {
        var result = AgentReviewService.validate(7,
                visualCandidate("请勿访问example.org，谨防诈骗", 0.98),
                allowExternalChannel());

        assertEquals("ALLOW", result.recommendation);
    }

    @Test
    void separateAntifraudWarningDoesNotHideVisualInvitation()
            throws Exception {
        var result = AgentReviewService.validate(7,
                visualCandidate("不要访问陌生网站，谨防诈骗。更多资讯请访问example.org", 0.98),
                allowExternalChannel());

        assertEquals("VIOLATION", result.recommendation);
    }

    private Map<String, Object> visualCandidate(String text,
            double confidence) {
        return Map.of(
                "candidateId", "11", "startMs", 1000L,
                "endMs", 2000L, "contextStartMs", 0L,
                "contextEndMs", 3000L,
                "types", List.of("EXTERNAL_CHANNEL"),
                "evidenceIds", List.of("21"),
                "evidence", List.of(Map.of(
                        "evidenceId", "21", "source", "OCR",
                        "rawText", text,
                        "recognitionConfidence", confidence)));
    }

    private com.fasterxml.jackson.databind.JsonNode allowExternalChannel()
            throws Exception {
        return json.readTree("""
            {"recommendation":"ALLOW","reason":"客观展示官方渠道",
             "ruleIds":["AD_EXTERNAL_CHANNEL"],"evidenceIds":["21"],
             "counterEvidenceIds":[],"exceptionConsidered":"官方渠道",
             "unresolvedQuestions":[]}
            """);
    }

    @Test
    void violationWinsEvenWithCoverageGap() {
        AgentAssessmentRow row = new AgentAssessmentRow();
        row.recommendation = "VIOLATION";
        assertEquals("VIOLATION", AgentReviewService.aggregate(
                List.of(row), List.of(Map.of("reason", "OCR_FAILED")),
                "PARTIAL"));
    }

    @Test
    void missingContextPreventsAllow() {
        assertEquals("ANALYSIS_INCOMPLETE", AgentReviewService.aggregate(
                List.of(), List.of(), "NOT_AVAILABLE"));
    }

    @Test
    void boundsLargeModelInputAndRetainsNearbySpeech() {
        List<Map<String, Object>> context = new ArrayList<>();
        for (int i = 0; i < 193; i++) {
            context.add(Map.of("source", "OCR", "startMs", i * 1_000L,
                    "endMs", i * 1_000L + 500));
        }
        context.add(Map.of("source", "ASR", "startMs", 150_000L,
                "endMs", 151_000L));
        var input = AgentReviewService.boundedInput(
                Map.of("startMs", 145_000L, "endMs", 155_000L),
                context, List.of(new byte[10], new byte[10]), 21);

        assertEquals(40, input.context().size());
        assertEquals(1, input.images().size());
        assertEquals(true, input.contextLimited());
        assertEquals(true, input.imageLimited());
        assertEquals(true, input.context().stream().anyMatch(item ->
                "ASR".equals(item.get("source"))));
    }

    @Test
    void groupsOcrLinesFromSameFrameWithoutLosingText() {
        List<Map<String, Object>> context = new ArrayList<>();
        for (int frame = 0; frame < 12; frame++) {
            for (int line = 0; line < 13; line++) {
                context.add(Map.of("source", "OCR",
                        "contextId", frame + "-" + line,
                        "startMs", 50_000L + frame * 1_000L,
                        "endMs", 50_500L + frame * 1_000L,
                        "rawText", "line-" + frame + "-" + line));
            }
        }
        for (int index = 0; index < 3; index++) {
            context.add(Map.of("source", "ASR",
                    "startMs", 49_000L + index * 3_000L,
                    "endMs", 50_000L + index * 3_000L,
                    "rawText", "speech-" + index));
        }

        var input = AgentReviewService.boundedInput(
                Map.of("startMs", 55_560L, "endMs", 60_000L),
                context, List.of(), 5);

        assertEquals(15, input.context().size());
        assertEquals(false, input.contextLimited());
        assertEquals(3, input.context().stream().filter(item ->
                "ASR".equals(item.get("source"))).count());
        String allText = input.context().stream()
                .map(item -> item.get("rawText").toString())
                .reduce("", (left, right) -> left + "\n" + right);
        for (int frame = 0; frame < 12; frame++) {
            for (int line = 0; line < 13; line++) {
                org.junit.jupiter.api.Assertions.assertTrue(
                        allText.contains("line-" + frame + "-" + line));
            }
        }
    }

    @Test
    void readsLongContextInShortWindowsAndDeduplicatesOverlap() {
        AnalysisService analysis = org.mockito.Mockito.mock(AnalysisService.class);
        var first = Map.<String, Object>of(
                "contextId", "1", "source", "ASR",
                "startMs", 14_000L, "endMs", 16_000L);
        var second = Map.<String, Object>of(
                "contextId", "2", "source", "OCR",
                "startMs", 20_000L, "endMs", 20_500L);
        var third = Map.<String, Object>of(
                "contextId", "3", "source", "OCR",
                "startMs", 31_000L, "endMs", 31_500L);
        org.mockito.Mockito.when(analysis.context(7, 0, 15_000))
                .thenReturn(Map.of("status", "COMPLETE",
                        "truncated", false, "items", List.of(first)));
        org.mockito.Mockito.when(analysis.context(7, 15_000, 30_000))
                .thenReturn(Map.of("status", "COMPLETE",
                        "truncated", false,
                        "items", List.of(first, second)));
        org.mockito.Mockito.when(analysis.context(7, 30_000, 35_000))
                .thenReturn(Map.of("status", "COMPLETE",
                        "truncated", false, "items", List.of(third)));

        var result = AgentReviewService.nearbyContext(analysis,
                7, 0, 35_000);

        assertEquals(3, result.items().size());
        assertEquals(false, result.truncated());
        assertEquals("COMPLETE", result.status());
    }
}
