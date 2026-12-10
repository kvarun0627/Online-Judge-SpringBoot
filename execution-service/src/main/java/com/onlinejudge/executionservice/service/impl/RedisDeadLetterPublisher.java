package com.onlinejudge.executionservice.service.impl;

import com.onlinejudge.executionservice.service.DeadLetterPublisher;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class RedisDeadLetterPublisher implements DeadLetterPublisher {

    public static final String DLQ_KEY = "oj:submissions:dlq";

    private final StringRedisTemplate redisTemplate;

    @Override
    public void publish(String originalId, Map<String, String> originalFields, long deliveryCount, String reason) {
        // Original fields first (e.g. "payload"), then our metadata - so a replay
        // tool can copy "payload" straight back onto oj:submissions:queued.
        Map<String, String> entry = new HashMap<>(originalFields);
        entry.put("dlq-original-id", originalId);
        entry.put("dlq-delivery-count", String.valueOf(deliveryCount));
        entry.put("dlq-reason", reason);
        entry.put("dlq-dead-lettered-at", Instant.now().toString());

        // XADD oj:submissions:dlq * payload ... dlq-original-id ... dlq-reason ...
        redisTemplate.opsForStream().add(DLQ_KEY, entry);
    }
}
