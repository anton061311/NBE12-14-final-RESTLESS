package com.restless.drop.application;

import java.time.Instant;

public record DropReservationResultEvent(Result result, Long reservationId, Long dropId, Long orderId,
                                         Long userId, Long paymentId, boolean retryable, Instant occurredAt) {
    public enum Result { REFUNDED, REFUND_REJECTED, PAYMENT_CONFIRMED, PAYMENT_FAILED, PAYMENT_REFUNDED }
}
