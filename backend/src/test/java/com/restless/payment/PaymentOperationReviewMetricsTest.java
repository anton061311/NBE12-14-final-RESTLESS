package com.restless.payment;

import com.restless.payment.application.*;
import com.restless.payment.application.pg.PgClient;
import com.restless.payment.infrastructure.PaymentRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.time.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PaymentOperationReviewMetricsTest {
    @Test
    void aggregateIsThrottledAndFailedObservationKeepsLastCount() {
        var payments = mock(PaymentRepository.class);
        var summary = mock(PaymentRepository.UnknownSummary.class);
        when(payments.summarizeUnknown()).thenReturn(summary);
        when(payments.countByOperationReviewOpenAtIsNotNull())
                .thenReturn(3L).thenThrow(new IllegalStateException("database unavailable")).thenReturn(0L);
        var clock = new PaymentReconciliationTest.MutableClock();
        var meters = new SimpleMeterRegistry();
        var reconciler = new PaymentReconciler(payments, mock(PaymentTransactions.class),
                mock(PgClient.class), clock, meters, new PaymentReconciliationProperties(
                100, Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(15)));
        reconciler.runOnce();
        assertThat(meters.get("payment.operation_review.open.count").gauge().value()).isEqualTo(3);
        clock.now = clock.now.plusSeconds(59);
        reconciler.runOnce();
        verify(payments, times(1)).countByOperationReviewOpenAtIsNotNull();
        clock.now = clock.now.plusSeconds(1);
        reconciler.runOnce();
        assertThat(meters.get("payment.operation_review.open.count").gauge().value()).isEqualTo(3);
        assertThat(meters.get("payment.reconcile.failure").tag("stage", "operation_review_count").counter().count()).isEqualTo(1);
        clock.now = clock.now.plusSeconds(60);
        reconciler.runOnce();
        assertThat(meters.get("payment.operation_review.open.count").gauge().value()).isZero();
    }
}
