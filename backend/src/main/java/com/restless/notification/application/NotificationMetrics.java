package com.restless.notification.application;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class NotificationMetrics {
    private static final List<String> TYPES = List.of("AUCTION_OUTBID", "AUCTION_WON", "AUCTION_SOLD",
            "AUCTION_UNSOLD", "CREDIT_REFUNDED", "CREDIT_REFUND_REJECTED", "FANMEETING_WON",
            "FANMEETING_PROMOTED", "FANMEETING_EXPIRED", "FANMEETING_PAYMENT_CONFIRMED",
            "FANMEETING_PAYMENT_FAILED", "FANMEETING_REFUNDED", "TICKET_CANCELLED", "TICKET_REFUNDED",
            "TICKET_REFUND_REJECTED", "TICKET_PAYMENT_CONFIRMED", "TICKET_PAYMENT_FAILED",
            "TICKET_PAYMENT_REFUNDED", "DROP_CANCELLED", "DROP_REFUNDED", "DROP_REFUND_REJECTED",
            "DROP_PAYMENT_CONFIRMED", "DROP_PAYMENT_FAILED", "DROP_PAYMENT_REFUNDED", "PAYMENT_OPERATION_REVIEW");
    private final MeterRegistry registry;

    public NotificationMetrics(@Qualifier("notificationExecutor") NotificationExecutor executor, MeterRegistry registry) {
        TYPES.forEach(type -> registry.counter("notification.saved", "type", type));
        List.of("rejected", "save", "cleanup").forEach(stage -> registry.counter("notification.failure", "stage", stage));
        registry.gauge("notification.queue.length", executor, NotificationExecutor::queueSize);
        this.registry = registry;
    }

    public void saved(String type) {
        registry.counter("notification.saved", "type", type).increment();
    }

    public void failure(String stage) {
        registry.counter("notification.failure", "stage", stage).increment();
    }
}
