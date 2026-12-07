package com.restless.ticketing.application;

import java.time.Instant;
import java.util.List;

public record TicketPerformanceCancelledEvent(Long performanceId, Instant cancelledAt, List<Recipient> recipients) {
    public TicketPerformanceCancelledEvent {
        recipients = List.copyOf(recipients);
    }

    public record Recipient(Long reservationId, Long userId, boolean refundReconciliationRequired) { }
}
