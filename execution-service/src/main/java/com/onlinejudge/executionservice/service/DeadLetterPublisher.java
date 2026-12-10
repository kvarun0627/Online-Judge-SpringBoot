package com.onlinejudge.executionservice.service;

import java.util.Map;

/**
 * Parks a message that automatic retries have given up on, so a human can
 * inspect it and replay it after fixing the cause. Nothing consumes the
 * dead-letter stream automatically - that would just recreate the poison loop.
 */
public interface DeadLetterPublisher {

    /**
     * @param originalId     stream ID of the failed message in its source stream
     * @param originalFields the failed message's fields, or an empty map if the
     *                       entry was already deleted/trimmed from the source stream
     * @param deliveryCount  how many times it was delivered before giving up
     * @param reason         short human-readable explanation
     */
    void publish(String originalId, Map<String, String> originalFields, long deliveryCount, String reason);
}
