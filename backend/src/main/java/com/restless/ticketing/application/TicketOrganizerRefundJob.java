package com.restless.ticketing.application;

import com.restless.payment.application.PaymentRefundService;
import com.restless.payment.application.RefundPaymentCommand;
import com.restless.ticketing.domain.TicketReservationStatus;
import com.restless.ticketing.infrastructure.TicketReservationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** PG 호출 중 DB 트랜잭션을 열지 않으며 예약별 고정 키를 사용한다. */
@Component
@RequiredArgsConstructor
public class TicketOrganizerRefundJob {
    private static final Logger log = LoggerFactory.getLogger(TicketOrganizerRefundJob.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private final TicketReservationRepository reservations;
    private final PaymentRefundService refunds;
    private final Clock clock;
    private final MeterRegistry meters;

    public void runOnce() {
        var local = clock.instant().atZone(ZONE);
        var today = local.toLocalDate().atTime(LocalTime.of(0, 30)).atZone(ZONE);
        run((local.isBefore(today) ? today.minusDays(1) : today).toInstant());
    }

    public void run(Instant cutoff) {
        long after = 0;
        while (true) {
            java.util.List<Long> page;
            try { page = reservations.findOrganizerRefundCandidates(cutoff, after); }
            catch (RuntimeException ex) { failure(null, ex); return; }
            if (page.isEmpty()) return;
            for (Long id : page) {
                try {
                    var reservation = reservations.findById(id).orElse(null);
                    if (reservation != null && reservation.getOrganizerCancelledAt() != null
                            && !reservation.getOrganizerCancelledAt().isAfter(cutoff)
                            && reservation.getStatus() == TicketReservationStatus.CONFIRMED
                            && reservation.getCurrentPaymentId() != null) {
                        var result = refunds.refund(new RefundPaymentCommand(reservation.getUserId(),
                                reservation.getCurrentPaymentId(), "ticket-organizer-cancel-" + id, "주최 측 공연 취소"));
                        meters.counter("ticketing.organizer_cancel_refund", "result", result.status().name()).increment();
                    }
                } catch (RuntimeException ex) { failure(id, ex); }
                after = id;
            }
        }
    }

    private void failure(Long id, RuntimeException ex) {
        log.error("주최 측 취소 환불 처리 실패 reservationId={} errorType={}", id, ex.getClass().getName());
        meters.counter("ticketing.organizer_cancel_refund", "result", "failure").increment();
    }
}
