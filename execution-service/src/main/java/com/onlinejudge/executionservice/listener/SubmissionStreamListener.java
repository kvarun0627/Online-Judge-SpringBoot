package com.onlinejudge.executionservice.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.executionservice.dto.ExecutionRequest;
import com.onlinejudge.executionservice.dto.ExecutionResult;
import com.onlinejudge.executionservice.service.CodeExecutionService;
import com.onlinejudge.executionservice.service.VerdictEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Slf4j
@Component
@RequiredArgsConstructor
public class SubmissionStreamListener implements StreamListener<String, MapRecord<String, String, String>> {

    public static final String STREAM_KEY = "oj:submissions:queued";
    public static final String GROUP_NAME = "execution-service-group";

    private final ObjectMapper objectMapper;
    private final CodeExecutionService codeExecutionService;
    private final VerdictEventPublisher verdictEventPublisher;
    private final StringRedisTemplate redisTemplate;

    /** Marker "this stream record's verdict was already published"; outlives any retry window. */
    private static final String JUDGED_KEY_PREFIX = "oj:submissions:judged:";
    private static final Duration JUDGED_MARKER_TTL = Duration.ofDays(1);

    @Override
    public void onMessage(MapRecord<String, String, String> record) {
        try {
            if (ackIfAlreadyJudged(record)) {
                return;
            }

            ExecutionRequest request = objectMapper.readValue(
                    record.getValue().get("payload"), ExecutionRequest.class);

            ExecutionResult result = codeExecutionService.execute(request);
            result.setSubmissionId(request.getSubmissionId());

            verdictEventPublisher.publish(result);

            // Remember the verdict is out BEFORE acking: if the ACK below fails, the
            // redelivery/reclaimer sees this marker and only re-ACKs - it won't re-run
            // the code or dead-letter it (which would publish a bogus INTERNAL_ERROR).
            redisTemplate.opsForValue().set(judgedKey(record), "1", JUDGED_MARKER_TTL);

            // Ack only after the verdict has been published successfully - if
            // publish() throws, this record stays pending and is retried
            // instead of being silently dropped.
            redisTemplate.opsForStream().acknowledge(STREAM_KEY, GROUP_NAME, record.getId());
        } catch (Exception e) {
            log.error("Failed to process submission event {}", record.getId(), e);
        }
    }

    /**
     * If an earlier delivery of this record already published its verdict (only the
     * ACK was lost), ACK it now and return true. Used by the listener and the reclaimer.
     */
    public boolean ackIfAlreadyJudged(MapRecord<String, String, String> record) {
        if (!Boolean.TRUE.equals(redisTemplate.hasKey(judgedKey(record)))) {
            return false;
        }
        log.warn("Submission event {} was already judged; re-ACKing only", record.getId());
        redisTemplate.opsForStream().acknowledge(STREAM_KEY, GROUP_NAME, record.getId());
        return true;
    }

    private static String judgedKey(MapRecord<String, String, String> record) {
        return JUDGED_KEY_PREFIX + record.getId().getValue();
    }
}
