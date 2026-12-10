package com.onlinejudge.executionservice.verdict;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class VerdictChainConfig {

    // Order matters: TLE, output-limit and crashes are checked before comparing output.
    // OLE comes before RE because the judge kills the program, which looks like a crash.
    @Bean
    public VerdictHandler verdictChain(TimeLimitHandler timeLimitHandler,
                                        OutputLimitHandler outputLimitHandler,
                                        RuntimeErrorHandler runtimeErrorHandler,
                                        WrongAnswerHandler wrongAnswerHandler,
                                        AcceptedHandler acceptedHandler) {
        timeLimitHandler.setNext(outputLimitHandler)
                .setNext(runtimeErrorHandler)
                .setNext(wrongAnswerHandler)
                .setNext(acceptedHandler);
        return timeLimitHandler;
    }
}
