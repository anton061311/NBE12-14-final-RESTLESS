package com.restless.fanmeeting.application;

import java.time.Instant;

public record FanMeetingOrderResultEvent(Result result, Long eventId, Long orderId, Long userId,
                                         Long paymentId, Instant occurredAt) {
    public enum Result {
        EXPIRED, PAYMENT_CONFIRMED, PAYMENT_FAILED, REFUNDED
    }
}
