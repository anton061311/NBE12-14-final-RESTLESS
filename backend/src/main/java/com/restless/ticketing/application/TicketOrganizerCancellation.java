package com.restless.ticketing.application;

import com.restless.concert.application.OrganizerCancellation;
import com.restless.ticketing.domain.TicketReservationStatus;
import com.restless.ticketing.infrastructure.TicketPurchaseLimitRepository;
import com.restless.ticketing.infrastructure.TicketRepository;
import com.restless.ticketing.infrastructure.SeatHoldRepository;
import com.restless.ticketing.infrastructure.TicketSeatRepository;
import com.restless.ticketing.domain.SeatHoldStatus;
import com.restless.ticketing.domain.TicketSeatStatus;
import com.restless.ticketing.infrastructure.TicketReservationRepository;
import java.time.Instant;
import java.util.ArrayList;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TicketOrganizerCancellation implements OrganizerCancellation {
    private final TicketReservationRepository reservations;
    private final TicketPurchaseLimitRepository limits;
    private final TicketRepository tickets;
    private final SeatHoldRepository holds;
    private final TicketSeatRepository seats;
    private final ApplicationEventPublisher events;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelReservations(Long performanceId, Instant cancelledAt) {
        var recipients = new ArrayList<TicketPerformanceCancelledEvent.Recipient>();
        for (Long id : reservations.findIdsForOrganizerCancellation(performanceId)) {
            var owner = reservations.findOwnerById(id).orElseThrow();
            limits.findByUserIdAndPerformanceId(owner.getUserId(), performanceId)
                    .orElseThrow(() -> new IllegalStateException("예약의 구매 관리 행이 없습니다."));
            var reservation = reservations.findLockedById(id).orElseThrow();
            if (!performanceId.equals(reservation.getPerformanceId()) || !owner.getUserId().equals(reservation.getUserId()))
                throw new IllegalStateException("예약의 회차 또는 사용자가 변경되었습니다.");
            if (reservation.getStatus() == TicketReservationStatus.RELEASED || reservation.getStatus() == TicketReservationStatus.CANCELLED) continue;
            boolean alreadyCancelled = reservation.getOrganizerCancelledAt() != null;
            if (!alreadyCancelled && reservation.getStatus() == TicketReservationStatus.CONFIRMED) {
                recipients.add(new TicketPerformanceCancelledEvent.Recipient(id, reservation.getUserId(), false));
            } else if (!alreadyCancelled && reservation.getStatus() == TicketReservationStatus.REFUND_RECONCILING) {
                recipients.add(new TicketPerformanceCancelledEvent.Recipient(id, reservation.getUserId(), true));
            }
            var issued = tickets.findAllByReservationIdOrderByPerformanceSeatIdAsc(id);
            boolean confirmed = reservation.getStatus() == TicketReservationStatus.CONFIRMED
                    || reservation.getStatus() == TicketReservationStatus.REFUND_PENDING
                    || reservation.getStatus() == TicketReservationStatus.REFUND_RECONCILING;
            if (confirmed) {
                var held = holds.findAllByReservationIdOrderByPerformanceSeatIdAsc(id);
                if (held.isEmpty() || issued.size() != held.size()) throw new IllegalStateException("확정 예약의 티켓과 선점 수가 일치하지 않습니다.");
                for (int index = 0; index < held.size(); index++) {
                    var hold = held.get(index);
                    var seat = seats.findLockedById(hold.getPerformanceSeatId()).orElseThrow();
                    var ticket = issued.get(index);
                    if (hold.getStatus() != SeatHoldStatus.CONFIRMED || seat.getStatus() != TicketSeatStatus.SOLD
                            || !hold.getId().equals(seat.getCurrentHoldId()) || !ticket.getPerformanceSeatId().equals(seat.getId())
                            || !performanceId.equals(ticket.getPerformanceId()) || ticket.getPriceAmount() != hold.getPriceAmount())
                        throw new IllegalStateException("확정 예약의 티켓과 좌석 소유권이 일치하지 않습니다.");
                }
            } else if (!issued.isEmpty()) throw new IllegalStateException("미확정 예약에 발급 티켓이 있습니다.");
            reservation.markOrganizerCancelled(cancelledAt);
            for (var ticket : issued) {
                if ("ISSUED".equals(ticket.getStatus())) ticket.cancelForOrganizer(cancelledAt);
                else if (!alreadyCancelled || !"CANCELLED".equals(ticket.getStatus()) || ticket.getCancelledAt() == null || ticket.getUsedAt() != null)
                    throw new IllegalStateException("주최 측 취소할 수 없는 티켓 상태입니다.");
            }
        }
        if (!recipients.isEmpty()) events.publishEvent(new TicketPerformanceCancelledEvent(performanceId, cancelledAt, recipients));
    }
}
