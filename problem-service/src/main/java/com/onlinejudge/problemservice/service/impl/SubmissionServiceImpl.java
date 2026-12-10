package com.onlinejudge.problemservice.service.impl;

import com.onlinejudge.problemservice.client.ExecutionRequest;
import com.onlinejudge.problemservice.client.ExecutionResult;
import com.onlinejudge.problemservice.client.ExecutionTestCase;
import com.onlinejudge.problemservice.client.SubmissionEventPublisher;
import com.onlinejudge.problemservice.dto.SubmissionRequest;
import com.onlinejudge.problemservice.dto.SubmissionResponse;
import com.onlinejudge.problemservice.entity.Question;
import com.onlinejudge.problemservice.entity.Submission;
import com.onlinejudge.problemservice.entity.VerdictStatus;
import com.onlinejudge.problemservice.exception.SubmissionNotFoundException;
import com.onlinejudge.problemservice.repository.SubmissionRepository;
import com.onlinejudge.problemservice.service.QuestionQueryService;
import com.onlinejudge.problemservice.service.SubmissionService;
import com.onlinejudge.problemservice.service.SubmissionVerdictUpdater;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class SubmissionServiceImpl implements SubmissionService, SubmissionVerdictUpdater {

    /** Statuses that mean "no verdict yet" - anything may replace them. */
    private static final Set<VerdictStatus> NOT_YET_JUDGED =
            EnumSet.of(VerdictStatus.PENDING, VerdictStatus.RUNNING);

    /** A real verdict may also repair an INTERNAL_ERROR (e.g. DLQ replay). */
    private static final Set<VerdictStatus> REPLACEABLE_BY_REAL_VERDICT =
            EnumSet.of(VerdictStatus.PENDING, VerdictStatus.RUNNING, VerdictStatus.INTERNAL_ERROR);

    private final SubmissionRepository submissionRepository;
    private final QuestionQueryService questionQueryService;
    private final SubmissionEventPublisher submissionEventPublisher; // was ExecutionClient

    @Override
    @Transactional
    public SubmissionResponse submit(Long questionId, SubmissionRequest request) {
        Question question = questionQueryService.getQuestionEntityOrThrow(questionId);

        Submission submission = Submission.builder()
                .questionId(questionId)
                .userId(request.getUserId())
                .language(request.getLanguage())
                .sourceCode(request.getSourceCode())
                .build(); // status defaults to PENDING
        submission = submissionRepository.save(submission);

        // Fire-and-forget: publish and return immediately. The verdict is not
        // known yet - it arrives later via applyVerdict(), called from
        // VerdictStreamListener once execution-service publishes it.
        submissionEventPublisher.publish(buildExecutionRequest(submission, question));

        return toResponse(submission); // status: PENDING
    }

    @Override
    @Transactional(readOnly = true)
    public SubmissionResponse getSubmission(Long submissionId) {
        Submission submission = submissionRepository.findById(submissionId)
                .orElseThrow(() -> new SubmissionNotFoundException(submissionId));
        return toResponse(submission);
    }

    /**
     * Idempotent: verdict events are delivered at-least-once (reclaimer retries,
     * Redis failover, lost replies), so the same or a stale verdict can arrive
     * more than once. Rules - first real verdict wins:
     * <ul>
     *   <li>a real verdict (anything except INTERNAL_ERROR) may replace PENDING,
     *       RUNNING or INTERNAL_ERROR - the last lets a DLQ replay repair a
     *       submission that was marked INTERNAL_ERROR during an outage</li>
     *   <li>INTERNAL_ERROR may only replace PENDING or RUNNING - a dead-letter
     *       must never overwrite a verdict the user has already seen</li>
     *   <li>anything else is a duplicate and is ignored (not an error, so the
     *       caller still ACKs the event)</li>
     * </ul>
     * Re-judging a submission on purpose must reset it to PENDING first.
     */
    @Override
    @Transactional
    public void applyVerdict(ExecutionResult result) {
        Long submissionId = result.getSubmissionId();
        VerdictStatus incoming = result.getStatus();
        if (submissionId == null || incoming == null) {
            // Unfixable by retrying; throwing leaves it un-ACKed -> retried -> DLQ.
            throw new IllegalArgumentException("Verdict event missing submissionId or status");
        }

        int updated = submissionRepository.updateVerdictIfStatusIn(
                submissionId,
                incoming,
                result.getRuntimeMs(),
                result.getMemoryKb(),
                result.getFailedTestCaseInfo(),
                Instant.now(),
                overwritableBy(incoming));

        if (updated == 1) {
            return;
        }

        // 0 rows: either the submission doesn't exist (a real failure - keep the
        // old behaviour of throwing so it is retried / dead-lettered) or it already
        // has a final verdict (a duplicate - ignore so the event gets ACKed).
        if (!submissionRepository.existsById(submissionId)) {
            throw new SubmissionNotFoundException(submissionId);
        }
        log.info("Ignoring {} verdict for submission {}: it already has a final verdict",
                incoming, submissionId);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isVerdictAlreadyApplied(ExecutionResult result) {
        if (result.getSubmissionId() == null || result.getStatus() == null) {
            return false;
        }
        return submissionRepository.findById(result.getSubmissionId())
                .map(s -> s.getStatus() == result.getStatus())
                .orElse(false);
    }

    private static Set<VerdictStatus> overwritableBy(VerdictStatus incoming) {
        return incoming == VerdictStatus.INTERNAL_ERROR
                ? NOT_YET_JUDGED
                : REPLACEABLE_BY_REAL_VERDICT;
    }

    private ExecutionRequest buildExecutionRequest(Submission submission, Question question) {
        List<ExecutionTestCase> testCases = question.getTestCases().stream()
                .map(tc -> ExecutionTestCase.builder()
                        .input(tc.getInput())
                        .expectedOutput(tc.getExpectedOutput())
                        .build())
                .toList();

        return ExecutionRequest.builder()
                .submissionId(submission.getId())
                .language(submission.getLanguage())
                .sourceCode(submission.getSourceCode())
                .timeLimitMs(question.getTimeLimitMs())
                .memoryLimitKb(question.getMemoryLimitKb())
                .testCases(testCases)
                .build();
    }

    private SubmissionResponse toResponse(Submission s) {
        return SubmissionResponse.builder()
                .submissionId(s.getId())
                .status(s.getStatus())
                .runtimeMs(s.getRuntimeMs())
                .memoryKb(s.getMemoryKb())
                .failedTestCaseInfo(s.getFailedTestCaseInfo())
                .build();
    }
}
