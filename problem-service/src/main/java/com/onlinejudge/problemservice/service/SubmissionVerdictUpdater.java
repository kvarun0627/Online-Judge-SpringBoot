package com.onlinejudge.problemservice.service;

import com.onlinejudge.problemservice.client.ExecutionResult;

// Second, narrow interface on the submission side - same ISP reasoning as
// QuestionCommandService/QuestionQueryService. Only VerdictStreamListener
// depends on this; SubmissionController never sees it.
public interface SubmissionVerdictUpdater {
    void applyVerdict(ExecutionResult result);

    /**
     * True if the submission already holds exactly this verdict - i.e. an earlier
     * delivery was applied and only its ACK was lost.
     */
    boolean isVerdictAlreadyApplied(ExecutionResult result);
}
