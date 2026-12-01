package com.restless.ticketing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.restless.payment.application.PaymentRefundService;
import com.restless.payment.application.RefundPaymentCommand;
import com.restless.payment.application.RefundPaymentResult;
import com.restless.payment.domain.PaymentRefundStatus;
import com.restless.ticketing.domain.TicketReservation;
import com.restless.ticketing.domain.TicketReservationStatus;
import com.restless.ticketing.infrastructure.TicketReservationRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TicketOrganizerRefundJobTest {
    @Test
    void beforeDailyRunUsesPreviousCutoff() {
        var reservations = mock(TicketReservationRepository.class);
        var refunds = mock(PaymentRefundService.class);
        var now = Instant.parse("2026-11-30T15:29:00Z");
        var cutoff = Instant.parse("2026-11-29T15:30:00Z");
        when(reservations.findOrganizerRefundCandidates(cutoff, 0)).thenReturn(List.of());
        new TicketOrganizerRefundJob(reservations, refunds, Clock.fixed(now, ZoneOffset.UTC), new SimpleMeterRegistry()).runOnce();
        verify(reservations).findOrganizerRefundCandidates(cutoff, 0);
        verifyNoInteractions(refunds);
    }

    @Test
    void usesDailyCutoffAndStableKeyWithoutStoppingAfterOneFailure() {
        var reservations = mock(TicketReservationRepository.class);
        var refunds = mock(PaymentRefundService.class);
        var now = Instant.parse("2026-11-30T15:31:00Z");
        var cutoff = Instant.parse("2026-11-30T15:30:00Z");
        when(reservations.findOrganizerRefundCandidates(cutoff, 0)).thenReturn(List.of(10L, 11L));
        when(reservations.findOrganizerRefundCandidates(cutoff, 11)).thenReturn(List.of());
        for (long id : List.of(10L, 11L)) {
            var reservation = mock(TicketReservation.class);
            when(reservation.getOrganizerCancelledAt()).thenReturn(cutoff.minusSeconds(1));
            when(reservation.getStatus()).thenReturn(TicketReservationStatus.CONFIRMED);
            when(reservation.getUserId()).thenReturn(7L);
            when(reservation.getCurrentPaymentId()).thenReturn(id + 100);
            when(reservations.findById(id)).thenReturn(Optional.of(reservation));
        }
        when(refunds.refund(any())).thenThrow(new IllegalStateException("first failure"))
                .thenReturn(new RefundPaymentResult(1L, PaymentRefundStatus.UNKNOWN));
        var job = new TicketOrganizerRefundJob(reservations, refunds, Clock.fixed(now, ZoneOffset.UTC), new SimpleMeterRegistry());
        job.runOnce();
        var commands = ArgumentCaptor.forClass(RefundPaymentCommand.class);
        verify(refunds, times(2)).refund(commands.capture());
        assertThat(commands.getAllValues()).extracting(RefundPaymentCommand::idempotencyKey)
                .containsExactly("ticket-organizer-cancel-10", "ticket-organizer-cancel-11");
    }

    @Test
    void permanentFailuresAcrossFirstHundredCandidatesDoNotStarveNextPage() {
        var reservations = mock(TicketReservationRepository.class);
        var refunds = mock(PaymentRefundService.class);
        var now = Instant.parse("2026-11-30T15:31:00Z");
        var cutoff = Instant.parse("2026-11-30T15:30:00Z");
        var firstPage = java.util.stream.LongStream.rangeClosed(1, 100).boxed().toList();
        when(reservations.findOrganizerRefundCandidates(cutoff, 0)).thenReturn(firstPage);
        when(reservations.findOrganizerRefundCandidates(cutoff, 100)).thenReturn(List.of(101L));
        when(reservations.findOrganizerRefundCandidates(cutoff, 101)).thenReturn(List.of());
        for (long id = 1; id <= 101; id++) {
            var reservation = mock(TicketReservation.class);
            when(reservation.getOrganizerCancelledAt()).thenReturn(cutoff.minusSeconds(1));
            when(reservation.getStatus()).thenReturn(TicketReservationStatus.CONFIRMED);
            when(reservation.getUserId()).thenReturn(7L);
            when(reservation.getCurrentPaymentId()).thenReturn(id + 1000);
            when(reservations.findById(id)).thenReturn(Optional.of(reservation));
        }
        var calls = new AtomicInteger();
        when(refunds.refund(any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() <= 100) throw new IllegalStateException("permanent PG failure");
            return new RefundPaymentResult(1L, PaymentRefundStatus.COMPLETED);
        });

        new TicketOrganizerRefundJob(reservations, refunds, Clock.fixed(now, ZoneOffset.UTC), new SimpleMeterRegistry()).runOnce();

        assertThat(calls).hasValue(101);
        verify(reservations).findOrganizerRefundCandidates(cutoff, 0);
        verify(reservations).findOrganizerRefundCandidates(cutoff, 100);
        verify(reservations).findOrganizerRefundCandidates(cutoff, 101);
        var commands = ArgumentCaptor.forClass(RefundPaymentCommand.class);
        verify(refunds, times(101)).refund(commands.capture());
        assertThat(commands.getAllValues().getLast().idempotencyKey()).isEqualTo("ticket-organizer-cancel-101");
    }
}
