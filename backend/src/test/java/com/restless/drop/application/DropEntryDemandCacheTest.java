package com.restless.drop.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.restless.drop.domain.Drop;
import com.restless.drop.infrastructure.DropQueueEntryRepository;
import com.restless.drop.infrastructure.DropRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SKU별 진입 마감 표시 (#660)")
class DropEntryDemandCacheTest {
    private static final long DROP = 7L;
    private static final long SKU = 70L;
    private static final long OTHER = 71L;
    private static final Instant START = Instant.parse("2026-11-30T05:00:00Z");
    private final DropQueueEntryRepository entries = mock(DropQueueEntryRepository.class);
    private final DropRepository drops = mock(DropRepository.class);
    private final Drop drop = mock(Drop.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MutableClock clock = new MutableClock(START);
    private final DropQueueSettings settings = new DropQueueSettings(Duration.ofSeconds(40), null, Duration.ofMinutes(5), 100);
    private final DropEntryDemandCache cache = cache(1.2);

    {
        when(drops.findById(DROP)).thenReturn(Optional.of(drop));
        when(drop.isOnSale(any())).thenAnswer(i -> ((Instant) i.getArgument(0)).isBefore(START.plusSeconds(3600)));
        when(drop.getClosesAt()).thenReturn(START.plusSeconds(3600));
    }

    private DropEntryDemandCache cache(double ratio) {
        return new DropEntryDemandCache(entries, drops, settings, clock, registry, ratio, Duration.ofSeconds(1));
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    /** SKU: available, waiting, admitted. OTHER: given row. */
    private void demand(long available, long waiting, long admitted, Object[] other) {
        when(entries.entryDemandOfDrop(eq(DROP), any(), any())).thenReturn(List.of(
                new Object[] {SKU, available, waiting, admitted}, other));
    }

    private void demand(long available, long waiting, long admitted) {
        demand(available, waiting, admitted, new Object[] {OTHER, 100L, 0L, 0L});
    }

    @Test
    @DisplayName("배수 0은 끈다: 거절하지 않고 DB도 읽지 않는다")
    void disabledNeverReadsOrRejects() {
        var off = cache(0);
        assertThat(off.admits(DROP, SKU, 1)).isTrue();
        off.entered(DROP, SKU);
        assertThat(off.rejects(DROP)).isFalse();
        assertThat(off.rejectsVariant(DROP, SKU)).isFalse();
        verify(entries, never()).entryDemandOfDrop(any(), any(), any());
    }

    @Test
    @DisplayName("배수는 0이거나 1 이상이어야 한다")
    void ratioBelowOneIsRejected() {
        assertThatThrownBy(() -> cache(0.9)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cache(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("수요가 재고 x 배수와 같으면 메모리 판단도 받고, 하나 더 넘으면 거절한다")
    void memoryMarkClosesOnlyAboveTheLimit() {
        demand(5, 4, 2); // 6 = 5 x 1.2
        assertThat(cache.admits(DROP, SKU, 5)).isTrue();
        assertThat(cache.rejectsVariant(DROP, SKU)).isFalse();
        assertThat(cache.rejects(DROP)).isFalse();
        cache.entered(DROP, SKU); // 7 > 6
        assertThat(cache.rejectsVariant(DROP, SKU)).isTrue();
        assertThat(cache.rejectsVariant(DROP, OTHER)).isFalse();
    }

    @Test
    @DisplayName("대기 + 허가가 재고 x 1.2를 넘는 순간부터 거절하고, 유효 시간 안에는 DB를 다시 읽지 않고 이 서버의 진입을 더한다")
    void rejectsOnceDemandExceedsStockTimesRatio() {
        demand(10, 8, 3); // 11 of limit 12
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
        cache.entered(DROP, SKU); // 12, not over 12
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
        cache.entered(DROP, SKU); // 13 > 12
        assertThat(cache.admits(DROP, SKU, 10)).isFalse();
        assertThat(cache.rejectsVariant(DROP, SKU)).isTrue();
        assertThat(cache.rejectsVariant(DROP, OTHER)).isFalse();
        verify(entries, times(1)).entryDemandOfDrop(eq(DROP), any(), any());
        assertThat(registry.counter("drop.queue.demand.rejected").count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("한 SKU만 마감이면 드롭 전체는 열려 있고, 다른 SKU가 품절이면 드롭 전체를 마감한다")
    void dropClosesOnlyWhenEverySkuIsClosedOrSoldOut() {
        demand(10, 13, 0);
        assertThat(cache.admits(DROP, SKU, 10)).isFalse();
        assertThat(cache.rejects(DROP)).isFalse();

        clock.advance(Duration.ofSeconds(1));
        demand(10, 13, 0, new Object[] {OTHER, 0L, 0L, 0L});
        assertThat(cache.admits(DROP, SKU, 10)).isFalse();
        assertThat(cache.rejects(DROP)).isTrue();
    }

    @Test
    @DisplayName("진입 전 확인은 메모리만 본다: 표시가 없거나 유효 시간이 지났으면 거절하지 않고 DB도 읽지 않는다")
    void variantCheckIsMemoryOnly() {
        assertThat(cache.rejectsVariant(DROP, SKU)).isFalse();
        verify(entries, never()).entryDemandOfDrop(any(), any(), any());
        demand(10, 20, 0);
        cache.admits(DROP, SKU, 10);
        assertThat(cache.rejectsVariant(DROP, SKU)).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.rejectsVariant(DROP, SKU)).isFalse();
        verify(entries, times(1)).entryDemandOfDrop(eq(DROP), any(), any());
    }

    @Test
    @DisplayName("허가가 만료되어 수요가 줄면 다음 재확인에서 다시 받는다 (재고 반환 재개)")
    void reopensAfterAdmissionsLapse() {
        demand(10, 6, 7, new Object[] {OTHER, 0L, 0L, 0L});
        assertThat(cache.admits(DROP, SKU, 10)).isFalse();
        assertThat(cache.rejects(DROP)).isTrue();

        clock.advance(Duration.ofSeconds(1));
        demand(10, 6, 0, new Object[] {OTHER, 0L, 0L, 0L});
        assertThat(cache.rejects(DROP)).isFalse();
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
        verify(entries, times(2)).entryDemandOfDrop(eq(DROP), any(), any());
    }

    @Test
    @DisplayName("마감 표시는 유효 시간 안에는 다시 읽지 않고, 지나면 필터 요청이 한 번 다시 읽는다")
    void filterRechecksOncePerTtl() {
        demand(10, 20, 0, new Object[] {OTHER, 0L, 0L, 0L});
        cache.admits(DROP, SKU, 10);
        clock.advance(Duration.ofMillis(999));
        assertThat(cache.rejects(DROP)).isTrue();
        verify(entries, times(1)).entryDemandOfDrop(eq(DROP), any(), any());
        clock.advance(Duration.ofMillis(1));
        assertThat(cache.rejects(DROP)).isTrue();
        assertThat(cache.rejects(DROP)).isTrue();
        verify(entries, times(2)).entryDemandOfDrop(eq(DROP), any(), any());
        assertThat(registry.counter("drop.queue.demand.recheck").count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("재확인이 실패하면 표시를 지우고 진입을 받는다")
    void recheckFailureFallsBackToNormalPath() {
        when(entries.entryDemandOfDrop(eq(DROP), any(), any())).thenThrow(new IllegalStateException("db down"));
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
        assertThat(cache.rejectsVariant(DROP, SKU)).isFalse();
        assertThat(registry.counter("drop.queue.demand.recheck.failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("판매가 끝났거나 판매 중이 아닌 드롭은 표시하지 않는다")
    void notOnSaleIsNeverClosed() {
        demand(10, 20, 0, new Object[] {OTHER, 0L, 0L, 0L});
        cache.admits(DROP, SKU, 10);
        assertThat(cache.rejects(DROP)).isTrue();
        clock.advance(Duration.ofSeconds(3600));
        assertThat(cache.rejects(DROP)).isFalse();
        assertThat(cache.rejectsVariant(DROP, SKU)).isFalse();
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
    }

    @Test
    @DisplayName("이 서버의 진입 수는 재확인 때 DB 값으로 바뀐다")
    void localCountResetsOnRecheck() {
        demand(10, 11, 0);
        cache.admits(DROP, SKU, 10);
        cache.entered(DROP, SKU);
        cache.entered(DROP, SKU);
        assertThat(cache.admits(DROP, SKU, 10)).isFalse();
        clock.advance(Duration.ofSeconds(1));
        demand(10, 11, 0);
        assertThat(cache.admits(DROP, SKU, 10)).isTrue();
    }
}
