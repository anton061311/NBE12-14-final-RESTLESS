package com.restless.ticketing.application;

import java.time.Instant;

public record TicketReservationResultEvent(Result result, Long reservationId, Long performanceId, Long orderId,
                                           Long userId, Long paymentId, boolean retryable, Instant occurredAt) {
    public enum Result { CANCELLED, REFUNDED, REFUND_REJECTED, PAYMENT_CONFIRMED, PAYMENT_FAILED, PAYMENT_REFUNDED }
}
