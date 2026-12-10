package com.onlinejudge.executionservice.verdict;

import com.onlinejudge.executionservice.model.RunOutcome;
import com.onlinejudge.executionservice.model.VerdictStatus;
import org.springframework.stereotype.Component;

@Component
public class OutputLimitHandler extends VerdictHandler {
    @Override
    protected VerdictStatus evaluate(RunOutcome outcome) {
        return outcome.isOutputLimitExceeded() ? VerdictStatus.OUTPUT_LIMIT_EXCEEDED : null;
    }
}
