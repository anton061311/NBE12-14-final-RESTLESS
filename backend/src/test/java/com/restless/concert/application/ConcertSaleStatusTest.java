package com.restless.concert.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.concert.domain.Performance;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("공연 판매 상태 계산")
class ConcertSaleStatusTest {
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");

    private static Performance window(long opensOffsetSeconds, long closesOffsetSeconds) {
        return Performance.create(1L, 1L, 1L, NOW.plusSeconds(86_400 * 7),
                NOW.plusSeconds(opensOffsetSeconds), NOW.plusSeconds(closesOffsetSeconds), 2, "SCHEDULED");
    }

    @Test
    @DisplayName("오픈 시각이 지나고 마감 전인 회차가 있으면 ON_SALE")
    void onSaleAfterOpen() {
        assertThat(ConcertQueryService.saleStatus(List.of(window(-1, 3600)), NOW)).isEqualTo("ON_SALE");
        assertThat(ConcertQueryService.saleStatus(List.of(window(0, 3600)), NOW)).isEqualTo("ON_SALE");
    }

    @Test
    @DisplayName("열리지 않은 회차만 남으면 UPCOMING, 하나라도 열려 있으면 ON_SALE")
    void upcomingOnlyBeforeAnyOpen() {
        assertThat(ConcertQueryService.saleStatus(List.of(window(60, 3600)), NOW)).isEqualTo("UPCOMING");
        assertThat(ConcertQueryService.saleStatus(List.of(window(60, 3600), window(-60, 3600)), NOW)).isEqualTo("ON_SALE");
        assertThat(ConcertQueryService.saleStatus(List.of(window(-7200, -3600), window(60, 3600)), NOW)).isEqualTo("UPCOMING");
    }

    @Test
    @DisplayName("모든 회차 예매가 마감됐거나 회차가 없으면 ENDED")
    void endedWhenAllClosed() {
        assertThat(ConcertQueryService.saleStatus(List.of(window(-7200, 0)), NOW)).isEqualTo("ENDED");
        assertThat(ConcertQueryService.saleStatus(List.of(), NOW)).isEqualTo("ENDED");
    }
}
