package com.restless.ticketing.application;

import com.restless.ticketing.application.dto.TicketReservationDetail;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.ticketing.domain.SeatHold;
import com.restless.ticketing.domain.TicketReservation;
import com.restless.ticketing.domain.TicketReservationStatus;
import com.restless.ticketing.infrastructure.SeatHoldRepository;
import com.restless.ticketing.infrastructure.TicketReservationRepository;
import com.restless.concert.application.ConcertQueryService;
import com.restless.ticketing.application.dto.TicketBookingAvailability;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TicketReservationQueryService {

    private static final Set<TicketReservationStatus> ACTIVE_STATUSES = Set.of(
            TicketReservationStatus.HELD, TicketReservationStatus.PAYMENT_PENDING, TicketReservationStatus.RECONCILING);

    private final TicketReservationRepository ticketReservationRepository;
    private final SeatHoldRepository seatHoldRepository;
    private final JdbcTemplate jdbc;
    private final ConcertQueryService concerts;

    /**
     * 좌석 화면 진입·F5마다 불리는 경로라 트랜잭션 없이 쿼리 두 개로 읽는다(#580, JFR에서 화면 진입 CPU의 약 46%).
     * 회차 한도는 공연 모듈에서, 본인 확정·선점 수량과 진행 중 예약 ID는 티켓팅 쿼리 한 문장으로 읽는다.
     * 한 문장이라 수량과 진행 중 예약은 같은 시점의 값이다. 진행 중 예약이 있을 때만 상세(예약·좌석)를 더 읽는다.
     * 표시용 값이고 선점 때 서버가 잠금 아래 한도와 활성 예약을 다시 검사한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TicketBookingAvailability getAvailability(Long userId, Long performanceId) {
        validateUser(userId);
        if (performanceId == null || performanceId <= 0) throw new BusinessException(ErrorCode.INVALID_REQUEST);
        int maximum = concerts.getMaxTicketsPerUser(performanceId);
        AvailabilityRow row = jdbc.queryForObject(AVAILABILITY_SQL, AVAILABILITY_ROW,
                userId, performanceId, userId, performanceId);
        TicketReservationDetail active = row.activeReservationId() == null ? null
                : ticketReservationRepository.findByIdAndUserId(row.activeReservationId(), userId)
                        .filter(reservation -> ACTIVE_STATUSES.contains(reservation.getStatus()))
                        .map(reservation -> toDetail(reservation,
                                seatHoldRepository.findAllByReservationIdOrderByPerformanceSeatIdAsc(reservation.getId()),
                                databaseNow()))
                        .orElse(null);
        return new TicketBookingAvailability(maximum, row.confirmed(), row.reserved(),
                Math.max(0, maximum - row.confirmed() - row.reserved()), active);
    }

    /** 본인 구매 관리 행의 확정·선점 수량(없으면 0)과 가장 최근 진행 중 예약 ID(없으면 NULL). */
    private static final String AVAILABILITY_SQL = """
            SELECT COALESCE(l.confirmed_count, 0), COALESCE(l.reserved_count, 0),
                   (SELECT r.id FROM ticket_reservations r
                    WHERE r.user_id = ? AND r.performance_id = ?
                      AND r.status IN ('HELD', 'PAYMENT_PENDING', 'RECONCILING')
                    ORDER BY r.created_at DESC, r.id DESC LIMIT 1)
            FROM (SELECT 1) one
            LEFT JOIN ticket_purchase_limits l ON l.user_id = ? AND l.performance_id = ?
            """;

    private static final RowMapper<AvailabilityRow> AVAILABILITY_ROW = (rs, row) ->
            new AvailabilityRow(rs.getInt(1), rs.getInt(2), rs.getObject(3, Long.class));

    record AvailabilityRow(int confirmed, int reserved, Long activeReservationId) { }

    public TicketReservationDetail getDetail(Long userId, Long reservationId) {
        validateUser(userId);
        if (reservationId == null || reservationId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        TicketReservation reservation = ticketReservationRepository.findByIdAndUserId(reservationId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return toDetail(reservation,
                seatHoldRepository.findAllByReservationIdOrderByPerformanceSeatIdAsc(reservationId), databaseNow());
    }

    public List<TicketReservationDetail> getActive(Long userId) {
        validateUser(userId);
        List<TicketReservation> reservations = ticketReservationRepository
                .findAllByUserIdAndStatusInOrderByCreatedAtDescIdDesc(userId, ACTIVE_STATUSES);
        if (reservations.isEmpty()) {
            return List.of();
        }
        List<Long> reservationIds = reservations.stream().map(TicketReservation::getId).toList();
        Map<Long, List<SeatHold>> holdsByReservation = seatHoldRepository
                .findAllByReservationIdInOrderByReservationIdAscPerformanceSeatIdAsc(reservationIds).stream()
                .collect(Collectors.groupingBy(SeatHold::getReservationId));
        Instant now = databaseNow();
        return reservations.stream()
                .map(reservation -> toDetail(reservation,
                        holdsByReservation.getOrDefault(reservation.getId(), List.of()), now))
                .toList();
    }

    private TicketReservationDetail toDetail(TicketReservation reservation, List<SeatHold> holds, Instant now) {
        List<TicketReservationDetail.ReservedSeat> seats = holds.stream()
                .map(hold -> new TicketReservationDetail.ReservedSeat(hold.getPerformanceSeatId(), hold.getPriceAmount()))
                .toList();
        return new TicketReservationDetail(reservation.getId(), reservation.getPerformanceId(), reservation.getStatus(),
                seats, reservation.getHoldExpiresAt(), reservation.isHoldExpired(now), reservation.getOrderId(),
                reservation.getPaymentExpiresAt(), reservation.getCreatedAt());
    }

    private Instant databaseNow() {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private void validateUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
    }
}
