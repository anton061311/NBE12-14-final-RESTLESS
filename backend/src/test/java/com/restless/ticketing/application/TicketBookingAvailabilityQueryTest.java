package com.restless.ticketing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.ConcertQueryService;
import com.restless.ticketing.application.TicketReservationQueryService.AvailabilityRow;
import com.restless.ticketing.domain.TicketReservation;
import com.restless.ticketing.domain.TicketReservationStatus;
import com.restless.ticketing.infrastructure.SeatHoldRepository;
import com.restless.ticketing.infrastructure.TicketReservationRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

@DisplayName("구매 가능 정보 조회")
class TicketBookingAvailabilityQueryTest {
    private final TicketReservationRepository reservations = mock(TicketReservationRepository.class);
    private final SeatHoldRepository holds = mock(SeatHoldRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ConcertQueryService concerts = mock(ConcertQueryService.class);
    private final TicketReservationQueryService service =
            new TicketReservationQueryService(reservations, holds, jdbc, concerts);

    @SuppressWarnings("unchecked")
    private void givenRow(AvailabilityRow row) {
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq(1L), eq(2L), eq(1L), eq(2L))).thenReturn(row);
    }

    @Test
    @DisplayName("진행 중 예약이 없으면 수량만 쿼리 한 문장으로 읽고 JPA 저장소를 부르지 않는다 (#580)")
    void availabilityWithoutActiveReservationSkipsRepositories() {
        when(concerts.getMaxTicketsPerUser(2L)).thenReturn(3);
        givenRow(new AvailabilityRow(1, 0, null));

        var result = service.getAvailability(1L, 2L);

        assertThat(result.maximum()).isEqualTo(3);
        assertThat(result.confirmed()).isEqualTo(1);
        assertThat(result.reserved()).isZero();
        assertThat(result.remaining()).isEqualTo(2);
        assertThat(result.activeReservation()).isNull();
        verifyNoInteractions(reservations, holds);
        verify(concerts, never()).getBookingPerformance(any());
    }

    @Test
    @DisplayName("진행 중 예약이 있으면 그 예약의 상세와 좌석만 읽는다")
    void availabilityLoadsOnlyTheActiveReservationDetail() {
        when(concerts.getMaxTicketsPerUser(2L)).thenReturn(3);
        givenRow(new AvailabilityRow(0, 2, 10L));
        var reservation = mock(TicketReservation.class);
        when(reservations.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(reservation));
        when(reservation.getId()).thenReturn(10L);
        when(reservation.getPerformanceId()).thenReturn(2L);
        when(reservation.getStatus()).thenReturn(TicketReservationStatus.HELD);
        when(reservation.getHoldExpiresAt()).thenReturn(Instant.parse("2026-11-25T00:10:00Z"));
        when(jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class))
                .thenReturn(LocalDateTime.parse("2026-11-25T00:00:00"));

        var result = service.getAvailability(1L, 2L);

        assertThat(result.remaining()).isEqualTo(1);
        assertThat(result.activeReservation().reservationId()).isEqualTo(10L);
        assertThat(result.activeReservation().performanceId()).isEqualTo(2L);
        verify(holds).findAllByReservationIdOrderByPerformanceSeatIdAsc(10L);
        verify(holds, never()).findAllByReservationIdInOrderByReservationIdAscPerformanceSeatIdAsc(any());
    }

    @Test
    @DisplayName("두 조회 사이에 예약이 진행 중이 아니게 되면 활성 예약을 보여 주지 않는다")
    void reservationThatLeftActiveStatusIsNotShown() {
        when(concerts.getMaxTicketsPerUser(2L)).thenReturn(3);
        givenRow(new AvailabilityRow(0, 1, 10L));
        var reservation = mock(TicketReservation.class);
        when(reservations.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(reservation));
        when(reservation.getStatus()).thenReturn(TicketReservationStatus.CONFIRMED);

        assertThat(service.getAvailability(1L, 2L).activeReservation()).isNull();
        verifyNoInteractions(holds);
    }

    @Test
    @DisplayName("공개 회차가 아니면 수량을 읽기 전에 404로 끝난다")
    void missingPerformanceKeepsNotFoundFailure() {
        var failure = new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다.");
        when(concerts.getMaxTicketsPerUser(2L)).thenThrow(failure);

        assertThatThrownBy(() -> service.getAvailability(1L, 2L)).isSameAs(failure);
        verifyNoInteractions(jdbc, reservations, holds);
    }
}
