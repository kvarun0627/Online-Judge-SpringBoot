package com.onlinejudge.executionservice.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.executionservice.dto.ExecutionRequest;
import com.onlinejudge.executionservice.dto.ExecutionResult;
import com.onlinejudge.executionservice.model.VerdictStatus;
import com.onlinejudge.executionservice.service.DeadLetterPublisher;
import com.onlinejudge.executionservice.service.VerdictEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Recovers submissions stuck in the consumer group's Pending Entries List (PEL):
 * <ul>
 *   <li>idle and delivered fewer than {@link #MAX_DELIVERIES} times -> claim and retry</li>
 *   <li>idle and delivered {@link #MAX_DELIVERIES}+ times -> poison: dead-letter it,
 *       tell the user via an INTERNAL_ERROR verdict, then ACK so the retry loop stops</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SubmissionPendingReclaimer {

    private static final Duration IDLE_THRESHOLD = Duration.ofSeconds(30);
    private static final int PENDING_SCAN_LIMIT = 50;
    private static final String RECLAIMER_CONSUMER = "reclaimer";

    /** Failed this many times already -> retrying again won't help. */
    static final int MAX_DELIVERIES = 3;

    private final StringRedisTemplate redisTemplate;
    private final SubmissionStreamListener listener;
    private final DeadLetterPublisher deadLetterPublisher;
    private final VerdictEventPublisher verdictEventPublisher;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 15000)
    public void reclaimStalePendingEntries() {
        StreamOperations<String, String, String> streamOps = redisTemplate.opsForStream();

        // XPENDING oj:submissions:queued execution-service-group - + 50
        PendingMessages pending = streamOps.pending(
                SubmissionStreamListener.STREAM_KEY,
                SubmissionStreamListener.GROUP_NAME,
                Range.unbounded(),
                PENDING_SCAN_LIMIT);

        if (pending == null || pending.isEmpty()) {
            return;
        }

        // Remember each stale entry's delivery count - XCLAIM's reply doesn't include it.
        Map<String, Long> deliveriesById = pending.stream()
                .filter(p -> p.getElapsedTimeSinceLastDelivery().compareTo(IDLE_THRESHOLD) > 0)
                .collect(Collectors.toMap(PendingMessage::getIdAsString, PendingMessage::getTotalDeliveryCount));

        if (deliveriesById.isEmpty()) {
            return;
        }

        // Claim BEFORE deciding retry vs dead-letter. XCLAIM is atomic and re-checks
        // min-idle server-side, so if two reclaimers race (two execution-service
        // instances), each message is won by exactly one of them - it can't be
        // retried twice or dead-lettered twice.
        // XCLAIM oj:submissions:queued execution-service-group reclaimer 30000 <ids...>
        List<MapRecord<String, String, String>> claimed = streamOps.claim(
                SubmissionStreamListener.STREAM_KEY,
                SubmissionStreamListener.GROUP_NAME,
                RECLAIMER_CONSUMER,
                IDLE_THRESHOLD,
                deliveriesById.keySet().stream().map(RecordId::of).toArray(RecordId[]::new));

        for (MapRecord<String, String, String> record : claimed) {
            long deliveries = deliveriesById.getOrDefault(record.getId().getValue(), 0L);
            try {
                if (listener.ackIfAlreadyJudged(record)) {
                    // Verdict was published on an earlier delivery; only the ACK was lost.
                    continue;
                }
                if (deliveries >= MAX_DELIVERIES) {
                    deadLetter(record, deliveries);
                } else {
                    log.warn("Retrying stale submission event {} (delivered {} time(s) so far)",
                            record.getId(), deliveries);
                    listener.onMessage(record);
                }
            } catch (Exception e) {
                // Not ACKed -> still in the PEL (now owned by "reclaimer"), so the
                // next run picks it up again. One bad record must not stop the rest.
                log.error("Failed to reclaim submission event {}", record.getId(), e);
            }
        }
    }

    private void deadLetter(MapRecord<String, String, String> record, long deliveries) {
        String id = record.getId().getValue();
        String reason = "Processing failed after " + deliveries + " deliveries";

        // Order matters: copy -> notify -> ACK. A crash before the ACK leaves it in
        // the PEL, so the next run dead-letters it again (a duplicate DLQ entry is
        // acceptable; a lost message is not).

        // 1. XADD oj:submissions:dlq * payload ... dlq-original-id ... dlq-reason ...
        deadLetterPublisher.publish(id, record.getValue(), deliveries, reason);

        // 2. XADD oj:verdicts:ready * payload {INTERNAL_ERROR} - so the user stops seeing PENDING
        notifyInternalError(record, reason);

        // 3. XACK - removes it from the PEL; the poison retry loop ends here
        redisTemplate.opsForStream().acknowledge(
                SubmissionStreamListener.STREAM_KEY, SubmissionStreamListener.GROUP_NAME, record.getId());

        log.error("Dead-lettered submission event {} to {} ({})", id, "oj:submissions:dlq", reason);
    }

    private void notifyInternalError(MapRecord<String, String, String> record, String reason) {
        ExecutionRequest request;
        try {
            request = objectMapper.readValue(record.getValue().get("payload"), ExecutionRequest.class);
        } catch (Exception e) {
            // Payload itself is broken -> we can't even tell which submission it was.
            // The DLQ entry is the only trace; a human has to resolve it.
            log.error("Dead-lettered event {} has an unreadable payload; cannot notify the user", record.getId(), e);
            return;
        }

        verdictEventPublisher.publish(ExecutionResult.builder()
                .submissionId(request.getSubmissionId())
                .status(VerdictStatus.INTERNAL_ERROR)
                .failedTestCaseInfo("Judge error: " + reason + ". Please resubmit later.")
                .build());
    }
}
