package com.restless.ticketing.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("티켓 고객 환불 정책")
class TicketReservationRefundPolicyTest {
    private static final ZoneId VENUE_ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalDate PERFORMANCE_DATE = LocalDate.of(2026, 12, 20);
    private static final Instant PERFORMANCE_START = PERFORMANCE_DATE.atTime(20, 0).atZone(VENUE_ZONE).toInstant();

    @Test
    @DisplayName("공연장 현지 날짜 기준 7일 전의 마지막 순간까지 전액 환불을 허용한다")
    void allowsLastMomentOfFullRefundDate() {
        TicketReservation reservation = confirmedReservation();
        Instant lastMoment = PERFORMANCE_DATE.minusDays(7).atTime(23, 59, 59).atZone(VENUE_ZONE).toInstant();

        assertThat(reservation.canRequestRefund(9001L, lastMoment, PERFORMANCE_START, VENUE_ZONE)).isTrue();
    }

    @Test
    @DisplayName("공연장 현지 날짜가 7일 전 구간을 지나면 80퍼센트·70퍼센트 구간과 취소 기한 전이라도 환불하지 않는다")
    void rejectsOutsideFullRefundDate() {
        TicketReservation reservation = confirmedReservation();
        Instant firstMomentAfterFullRefundDate = PERFORMANCE_DATE.minusDays(6).atStartOfDay(VENUE_ZONE).toInstant();
        Instant partialRefundDate = PERFORMANCE_DATE.minusDays(2).atTime(12, 0).atZone(VENUE_ZONE).toInstant();
        Instant afterCancellationDeadline = PERFORMANCE_DATE.minusDays(1).atTime(17, 0).atZone(VENUE_ZONE).toInstant();

        assertThat(reservation.canRequestRefund(9001L, firstMomentAfterFullRefundDate, PERFORMANCE_START, VENUE_ZONE)).isFalse();
        assertThat(reservation.canRequestRefund(9001L, partialRefundDate, PERFORMANCE_START, VENUE_ZONE)).isFalse();
        assertThat(reservation.canRequestRefund(9001L, afterCancellationDeadline, PERFORMANCE_START, VENUE_ZONE)).isFalse();
    }

    @Test
    @DisplayName("UTC 날짜와 공연장 현지 날짜가 다르면 공연장 시간대로 환불 구간을 판정한다")
    void usesVenueLocalDateAtUtcDateBoundary() {
        TicketReservation reservation = confirmedReservation();
        Instant startsAt = LocalDate.of(2026, 12, 18).atTime(0, 30).atZone(VENUE_ZONE).toInstant();
        Instant now = Instant.parse("2026-12-11T14:30:00Z"); // UTC 날짜는 12월 11일, 현지 날짜는 12월 11일 23:30

        assertThat(now.atZone(ZoneId.of("UTC")).toLocalDate()).isEqualTo(LocalDate.of(2026, 12, 11));
        assertThat(now.atZone(VENUE_ZONE).toLocalDate()).isEqualTo(LocalDate.of(2026, 12, 11));
        assertThat(reservation.canRequestRefund(9001L, now, startsAt, VENUE_ZONE)).isTrue();
    }

    private TicketReservation confirmedReservation() {
        Instant checkoutAt = Instant.parse("2026-12-01T00:00:00Z");
        TicketReservation reservation = TicketReservation.createHeld(1L, 2L, "refund-policy", new byte[32],
                checkoutAt.plusSeconds(240), checkoutAt.minusSeconds(60));
        reservation.startCheckout(7001L, checkoutAt, checkoutAt.plusSeconds(300));
        Instant attemptAt = checkoutAt.plusSeconds(10);
        assertThat(reservation.startApproval(9001L, attemptAt, attemptAt)).isTrue();
        reservation.confirmPayment(9001L, attemptAt);
        return reservation;
    }
}
