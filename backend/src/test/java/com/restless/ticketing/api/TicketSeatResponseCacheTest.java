package com.restless.ticketing.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.ticketing.application.TicketSeatQueryService;
import com.restless.ticketing.application.dto.TicketSeatInfo;
import com.restless.ticketing.application.dto.TicketSeatState;
import com.restless.ticketing.domain.TicketSeatStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("좌석 조회 응답 공유 캐시")
class TicketSeatResponseCacheTest {
    private static final Duration TTL = Duration.ofMillis(500);
    private final TicketSeatQueryService seats = mock(TicketSeatQueryService.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-28T00:00:00Z"));

    @Test
    @DisplayName("유효 시간 안에는 같은 회차를 한 번만 계산하고 같은 바이트를 준다")
    void sharesBytesWithinTtl() {
        when(seats.getSeats(1L)).thenReturn(List.of(seat(10L, TicketSeatStatus.AVAILABLE)));
        var cache = cache();

        var first = cache.get(1L);
        clock.advance(TTL.minusMillis(1));
        var second = cache.get(1L);

        assertThat(second).isSameAs(first);
        assertThat(new String(first.json())).isEqualTo(json.writeValueAsString(List.of(seat(10L, TicketSeatStatus.AVAILABLE))));
        verify(seats, times(1)).getSeats(1L);
    }

    @Test
    @DisplayName("유효 시간이 지나면 새 상태를 계산한다")
    void reloadsAfterTtl() {
        when(seats.getSeats(1L)).thenReturn(List.of(seat(10L, TicketSeatStatus.AVAILABLE)),
                List.of(seat(10L, TicketSeatStatus.HELD)));
        var cache = cache();

        cache.get(1L);
        clock.advance(TTL);

        assertThat(new String(cache.get(1L).json())).contains("\"HELD\"");
        verify(seats, times(2)).getSeats(1L);
    }

    @Test
    @DisplayName("gzip 바이트는 같은 JSON 본문을 압축한 것이다")
    void gzipMatchesJson() throws Exception {
        when(seats.getSeats(1L)).thenReturn(List.of(seat(10L, TicketSeatStatus.AVAILABLE), seat(11L, TicketSeatStatus.SOLD)));
        var response = cache().get(1L);

        try (var in = new GZIPInputStream(new ByteArrayInputStream(response.gzip()))) {
            assertThat(in.readAllBytes()).isEqualTo(response.json());
        }
    }

    @Test
    @DisplayName("없는 회차 같은 실패는 기억하지 않는다")
    void doesNotCacheFailure() {
        when(seats.getSeats(1L)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND))
                .thenReturn(List.of(seat(10L, TicketSeatStatus.AVAILABLE)));
        var cache = cache();

        assertThatThrownBy(() -> cache.get(1L)).isInstanceOf(BusinessException.class);
        assertThat(cache.get(1L).json()).isNotEmpty();
        verify(seats, times(2)).getSeats(1L);
    }

    @Test
    @DisplayName("같은 회차를 동시에 처음 찾으면 한 번만 계산한다")
    void loadsOnceForConcurrentFirstRequests() throws Exception {
        var loads = new AtomicInteger();
        var release = new CountDownLatch(1);
        when(seats.getSeats(1L)).thenAnswer(invocation -> {
            loads.incrementAndGet();
            release.await(5, TimeUnit.SECONDS);
            return List.of(seat(10L, TicketSeatStatus.AVAILABLE));
        });
        var cache = cache();
        int callers = 8;
        var ready = new CountDownLatch(callers);
        var pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<TicketSeatResponseCache.SeatResponse>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    return cache.get(1L);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(100);
            release.countDown();
            var first = results.get(0).get(5, TimeUnit.SECONDS);
            for (var result : results) assertThat(result.get(5, TimeUnit.SECONDS)).isSameAs(first);
        } finally {
            pool.shutdownNow();
        }
        assertThat(loads).hasValue(1);
    }

    @Test
    @DisplayName("상태 응답은 좌석 응답과 따로 유효 시간 동안 공유하고 지나면 새로 계산한다")
    void sharesStatesSeparatelyWithinTtl() throws Exception {
        when(seats.getSeatStates(1L)).thenReturn(List.of(new TicketSeatState(10L, TicketSeatStatus.AVAILABLE)),
                List.of(new TicketSeatState(10L, TicketSeatStatus.HELD)));
        var cache = cache();

        var first = cache.getStates(1L);
        clock.advance(TTL.minusMillis(1));
        assertThat(cache.getStates(1L)).isSameAs(first);
        assertThat(new String(first.json())).isEqualTo(json.writeValueAsString(List.of(new TicketSeatState(10L, TicketSeatStatus.AVAILABLE))));
        try (var in = new GZIPInputStream(new ByteArrayInputStream(first.gzip()))) {
            assertThat(in.readAllBytes()).isEqualTo(first.json());
        }
        clock.advance(Duration.ofMillis(1));
        assertThat(new String(cache.getStates(1L).json())).contains("\"HELD\"");
        verify(seats, times(2)).getSeatStates(1L);
        verify(seats, never()).getSeats(1L);
    }

    @Test
    @DisplayName("상태 계산 실패는 기억하지 않는다")
    void doesNotCacheStateFailure() {
        when(seats.getSeatStates(1L)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND))
                .thenReturn(List.of(new TicketSeatState(10L, TicketSeatStatus.AVAILABLE)));
        var cache = cache();

        assertThatThrownBy(() -> cache.getStates(1L)).isInstanceOf(BusinessException.class);
        assertThat(cache.getStates(1L).json()).isNotEmpty();
        verify(seats, times(2)).getSeatStates(1L);
    }

    @Test
    @DisplayName("유효 시간은 0보다 커야 한다")
    void rejectsNonPositiveTtl() {
        assertThatThrownBy(() -> new TicketSeatResponseCache(seats, json, new SimpleMeterRegistry(), true, Duration.ZERO, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("조회 중 비공개되어 로딩이 유효 시간보다 오래 걸리면 이전 좌석을 반환하지 않는다")
    void discardsSlowLoadAndRechecksPublication() {
        when(seats.getSeats(1L)).thenAnswer(invocation -> {
            clock.advance(Duration.ofMillis(600));
            return List.of(seat(10L, TicketSeatStatus.AVAILABLE));
        }).thenThrow(new BusinessException(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> cache().get(1L)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(seats, times(2)).getSeats(1L);
    }

    @Test
    @DisplayName("상태 응답도 오래 걸린 로딩을 버리고 공개 상태를 다시 확인한다")
    void discardsSlowStateLoadAndRechecksPublication() {
        when(seats.getSeatStates(1L)).thenAnswer(invocation -> {
            clock.advance(Duration.ofMillis(600));
            return List.of(new TicketSeatState(10L, TicketSeatStatus.AVAILABLE));
        }).thenThrow(new BusinessException(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> cache().getStates(1L)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(seats, times(2)).getSeatStates(1L);
    }

    @Test
    @DisplayName("느린 조회가 반복되면 오래된 응답을 반환하지 않고 재시도를 제한한다")
    void boundsRetriesForRepeatedSlowLoads() {
        when(seats.getSeats(1L)).thenAnswer(invocation -> {
            clock.advance(TTL);
            return List.of(seat(10L, TicketSeatStatus.AVAILABLE));
        });
        assertThatThrownBy(() -> cache().get(1L)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(ErrorCode.SERVER_BUSY);
        verify(seats, times(3)).getSeats(1L);
    }

    @Test
    @DisplayName("응답 캐시 유효 시간은 500ms를 넘길 수 없다")
    void rejectsTtlAbovePublicationLimit() {
        assertThatThrownBy(() -> new TicketSeatResponseCache(seats, json, new SimpleMeterRegistry(), true, Duration.ofMillis(501), () -> TimeUnit.MILLISECONDS.toNanos(clock.millis())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("벽시계 역행과 무관하게 두 응답은 단조 경과 시간으로 만료된다")
    void expirationUsesMonotonicElapsedTime() {
        var elapsed = new java.util.concurrent.atomic.AtomicLong();
        var cache = new TicketSeatResponseCache(seats, json, new SimpleMeterRegistry(), true, TTL, elapsed::get);
        when(seats.getSeats(1L)).thenReturn(List.of(seat(10L, TicketSeatStatus.AVAILABLE)))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND));
        when(seats.getSeatStates(1L)).thenReturn(List.of(new TicketSeatState(10L, TicketSeatStatus.AVAILABLE)))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND));
        cache.get(1L);
        cache.getStates(1L);
        elapsed.addAndGet(TimeUnit.MILLISECONDS.toNanos(400));
        clock.advance(Duration.ofMillis(-400));
        elapsed.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        assertThatThrownBy(() -> cache.get(1L)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> cache.getStates(1L)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    private TicketSeatResponseCache cache() {
        return new TicketSeatResponseCache(seats, json, new SimpleMeterRegistry(), true, TTL, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()));
    }

    private static TicketSeatInfo seat(long id, TicketSeatStatus status) {
        return new TicketSeatInfo(id, id + 100, "A", "1", String.valueOf(id), new BigDecimal("10.25"), new BigDecimal("-5.25"),
                "VIP", 100000, status);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
