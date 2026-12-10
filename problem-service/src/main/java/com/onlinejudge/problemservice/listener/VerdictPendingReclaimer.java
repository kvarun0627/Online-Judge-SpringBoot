package com.onlinejudge.problemservice.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.problemservice.client.DeadLetterPublisher;
import com.onlinejudge.problemservice.client.ExecutionResult;
import com.onlinejudge.problemservice.entity.VerdictStatus;
import com.onlinejudge.problemservice.service.SubmissionVerdictUpdater;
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
 * Recovers verdict events stuck in problem-service-group's Pending Entries List (PEL),
 * e.g. because applyVerdict() failed (DB briefly down, submission row missing, bad JSON):
 * <ul>
 *   <li>idle and delivered fewer than {@link #MAX_DELIVERIES} times -> claim and retry</li>
 *   <li>idle and delivered {@link #MAX_DELIVERIES}+ times -> poison: dead-letter it,
 *       best-effort mark the submission INTERNAL_ERROR, then ACK so the retry loop stops</li>
 * </ul>
 * Applying a verdict is a quick DB update, so a short idle threshold is safe here
 * (unlike execution-service, where a legitimate job can run for a long time).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VerdictPendingReclaimer {

    private static final Duration IDLE_THRESHOLD = Duration.ofSeconds(30);
    private static final int PENDING_SCAN_LIMIT = 50;
    private static final String RECLAIMER_CONSUMER = "reclaimer";

    /** Failed this many times already -> retrying again won't help. */
    static final int MAX_DELIVERIES = 3;

    private final StringRedisTemplate redisTemplate;
    private final VerdictStreamListener listener;
    private final DeadLetterPublisher deadLetterPublisher;
    private final SubmissionVerdictUpdater submissionVerdictUpdater;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 15000)
    public void reclaimStalePendingEntries() {
        StreamOperations<String, String, String> streamOps = redisTemplate.opsForStream();

        // XPENDING oj:verdicts:ready problem-service-group - + 50
        PendingMessages pending = streamOps.pending(
                VerdictStreamListener.STREAM_KEY,
                VerdictStreamListener.GROUP_NAME,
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

        // Claim BEFORE deciding retry vs dead-letter: XCLAIM is atomic, so if two
        // problem-service instances race, each message is won by exactly one of them.
        // XCLAIM oj:verdicts:ready problem-service-group reclaimer 30000 <ids...>
        List<MapRecord<String, String, String>> claimed = streamOps.claim(
                VerdictStreamListener.STREAM_KEY,
                VerdictStreamListener.GROUP_NAME,
                RECLAIMER_CONSUMER,
                IDLE_THRESHOLD,
                deliveriesById.keySet().stream().map(RecordId::of).toArray(RecordId[]::new));

        for (MapRecord<String, String, String> record : claimed) {
            long deliveries = deliveriesById.getOrDefault(record.getId().getValue(), 0L);
            try {
                if (alreadyApplied(record)) {
                    // The DB update succeeded on an earlier delivery; only the ACK was lost.
                    // Just ACK - dead-lettering would wrongly write INTERNAL_ERROR.
                    log.warn("Verdict event {} was already applied; re-ACKing only", record.getId());
                    redisTemplate.opsForStream().acknowledge(
                            VerdictStreamListener.STREAM_KEY, VerdictStreamListener.GROUP_NAME, record.getId());
                } else if (deliveries >= MAX_DELIVERIES) {
                    deadLetter(record, deliveries);
                } else {
                    log.warn("Retrying stale verdict event {} (delivered {} time(s) so far)",
                            record.getId(), deliveries);
                    listener.onMessage(record);
                }
            } catch (Exception e) {
                // Not ACKed -> still in the PEL (owned by "reclaimer"); next run retries.
                log.error("Failed to reclaim verdict event {}", record.getId(), e);
            }
        }
    }

    private boolean alreadyApplied(MapRecord<String, String, String> record) {
        try {
            ExecutionResult result = objectMapper.readValue(
                    record.getValue().get("payload"), ExecutionResult.class);
            return submissionVerdictUpdater.isVerdictAlreadyApplied(result);
        } catch (Exception e) {
            return false; // unreadable payload / DB down -> normal retry / dead-letter path
        }
    }

    private void deadLetter(MapRecord<String, String, String> record, long deliveries) {
        String id = record.getId().getValue();
        String reason = "Applying verdict failed after " + deliveries + " deliveries";

        // Order matters: copy -> mark -> ACK. A crash before the ACK leaves it in the
        // PEL, so the next run dead-letters it again (duplicate DLQ entry is fine;
        // a lost verdict is not).

        // 1. XADD oj:verdicts:dlq * payload ... dlq-original-id ... dlq-reason ...
        deadLetterPublisher.publish(id, record.getValue(), deliveries, reason);

        // 2. Best effort: get the user off PENDING
        markInternalError(record, reason);

        // 3. XACK - removes it from the PEL; the poison retry loop ends here
        redisTemplate.opsForStream().acknowledge(
                VerdictStreamListener.STREAM_KEY, VerdictStreamListener.GROUP_NAME, record.getId());

        log.error("Dead-lettered verdict event {} to {} ({})", id, "oj:verdicts:dlq", reason);
    }

    /**
     * The real verdict couldn't be applied, but if we can tell which submission it
     * was, flip it from PENDING to INTERNAL_ERROR so the user isn't left polling
     * forever. The original verdict is preserved in the DLQ and can be replayed.
     * Expected to fail in some cases (unreadable payload, submission row missing,
     * DB still down) - that's fine, the DLQ entry is the record of truth.
     */
    private void markInternalError(MapRecord<String, String, String> record, String reason) {
        try {
            ExecutionResult original = objectMapper.readValue(
                    record.getValue().get("payload"), ExecutionResult.class);

            submissionVerdictUpdater.applyVerdict(ExecutionResult.builder()
                    .submissionId(original.getSubmissionId())
                    .status(VerdictStatus.INTERNAL_ERROR)
                    .failedTestCaseInfo("Judge error: " + reason + ". Please resubmit later.")
                    .build());
        } catch (Exception e) {
            log.error("Dead-lettered verdict event {} but could not mark its submission INTERNAL_ERROR",
                    record.getId(), e);
        }
    }
}
