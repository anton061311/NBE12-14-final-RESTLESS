package com.restless.ticketing.application.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.BookingPerformance;
import com.restless.ticketing.application.queue.TicketQueueService.QueueView;
import com.restless.ticketing.application.queue.TicketQueueService.Status;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("티켓팅 대기열 진입·순번 조회 (ADR-0010, 서버 메모리 번호표)")
class TicketQueueServiceTest {
    private static final String KEY = "test-signing-key-test-signing-key-0123";
    private static final long PERFORMANCE = 5;
    private static final Instant OPENS = Instant.parse("2026-12-01T03:00:00Z");
    private static final int RATE = 10; // 서버 한 대 초당 10명, B = 10명
    private static final Duration PASS_TTL = Duration.ofMinutes(15);

    private final MutableClock clock = new MutableClock(OPENS);
    private final ConcertQueryService concerts = mock(ConcertQueryService.class);
    private TicketQueueService queue;

    @BeforeEach
    void setUp() {
        when(concerts.findPublishedBookingPerformance(PERFORMANCE)).thenReturn(Optional.of(
                new BookingPerformance(1L, OPENS, OPENS.plus(Duration.ofDays(1)), 4)));
        queue = server();
    }

    /** 같은 설정의 서버 한 대. 서버마다 번호표가 따로다. */
    private TicketQueueService server() {
        return new TicketQueueService(concerts, clock, KEY, RATE, 1, 2, PASS_TTL, Duration.ofDays(2));
    }

    private ErrorCode error(Callable<?> call) {
        try {
            call.call();
        } catch (BusinessException e) {
            return e.getErrorCode();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("expected BusinessException");
    }

    private void fillBurst() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
    }

    @Test
    @DisplayName("삭제된 회차는 대기열 진입과 조회에 즉시 반영된다")
    void deletedPerformanceIsNotServedFromQueueCache() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
        QueueView entered = queue.enter(11L, PERFORMANCE);
        when(concerts.findPublishedBookingPerformance(PERFORMANCE)).thenReturn(Optional.empty());
        assertThat(error(() -> queue.enter(12L, PERFORMANCE))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(error(() -> queue.status(11L, PERFORMANCE, entered.ticket()))).isEqualTo(ErrorCode.NOT_FOUND);
        queue.requirePass(1L, PERFORMANCE, null);
    }

    @Test
    @DisplayName("오픈 순간 몰리면 앞의 B명은 바로 입장권을 받고 나머지는 번호 순서로 초당 R명씩 들어간다")
    void burstAtOpenAdmitsBThenRate() {
        List<QueueView> views = new ArrayList<>();
        for (long user = 1; user <= 15; user++) views.add(queue.enter(user, PERFORMANCE));

        assertThat(views.subList(0, 10)).allMatch(v -> v.status() == Status.ADMITTED && v.pass() != null);
        assertThat(views.get(0).passExpiresAt()).isEqualTo(OPENS.plus(PASS_TTL));
        assertThat(views.subList(10, 15)).allMatch(v -> v.status() == Status.WAITING);
        assertThat(views.subList(10, 15).stream().map(QueueView::number)).containsExactly(11L, 12L, 13L, 14L, 15L);
        QueueView last = views.get(14);
        assertThat(last.ahead()).isEqualTo(5);
        assertThat(last.admitAt()).isEqualTo(OPENS.plusMillis(500));
        assertThat(last.pollAfterMs()).isEqualTo(500);

        clock.advance(200);
        assertThat(queue.status(15L, PERFORMANCE, last.ticket()).ahead()).isEqualTo(3);
        assertThat(queue.status(12L, PERFORMANCE, views.get(11).ticket()).status()).isEqualTo(Status.ADMITTED);

        clock.advance(300);
        QueueView admitted = queue.status(15L, PERFORMANCE, last.ticket());
        assertThat(admitted.status()).isEqualTo(Status.ADMITTED);
        assertThat(admitted.passExpiresAt()).isEqualTo(OPENS.plusMillis(500).plus(PASS_TTL));
        assertThat(queue.tokens().readPass(admitted.pass())).hasValueSatisfying(p -> {
            assertThat(p.userId()).isEqualTo(15);
            assertThat(p.performanceId()).isEqualTo(PERFORMANCE);
        });
    }

    @Test
    @DisplayName("한산하던 뒤에 몰려도 입장 번호가 앞서 나가 있지 않아 앞의 B명만 바로 들어간다")
    void quietPeriodDoesNotLetLaterBurstThrough() {
        queue.enter(1L, PERFORMANCE);
        clock.advance(Duration.ofMinutes(10).toMillis()); // 계산만 하면 입장 번호가 6,000을 넘는다

        List<QueueView> burst = new ArrayList<>();
        for (long user = 101; user <= 125; user++) burst.add(queue.enter(user, PERFORMANCE));

        assertThat(burst.subList(0, 10)).allMatch(v -> v.status() == Status.ADMITTED);
        assertThat(burst.subList(10, 25)).allMatch(v -> v.status() == Status.WAITING);
        assertThat(burst.get(24).ahead()).isEqualTo(15);
        clock.advance(1_500);
        assertThat(queue.status(125L, PERFORMANCE, burst.get(24).ticket()).status()).isEqualTo(Status.ADMITTED);
    }

    @Test
    @DisplayName("순번 조회 간격은 차례까지 남은 시간이고 0.5초~30초로 묶는다")
    void pollAfterFollowsTimeUntilTurn() {
        fillBurst();
        for (long user = 11; user <= 400; user++) queue.enter(user, PERFORMANCE);
        QueueView far = queue.enter(401L, PERFORMANCE); // 차례까지 39초
        assertThat(far.pollAfterMs()).isEqualTo(30_000);
        clock.advance(30_000);
        QueueView near = queue.status(401L, PERFORMANCE, far.ticket());
        assertThat(near.pollAfterMs()).isEqualTo(far.admitAt().toEpochMilli() - clock.millis());
        assertThat(near.admitAt()).isEqualTo(far.admitAt());
    }

    @Test
    @DisplayName("같은 대기표는 몇 번 조회해도, 어느 서버에서 조회해도 같은 만료 시각의 입장권을 받는다")
    void sameTicketGivesSamePassOnAnyServer() {
        fillBurst();
        QueueView waiting = queue.enter(50L, PERFORMANCE);
        clock.advance(100);
        QueueView first = queue.status(50L, PERFORMANCE, waiting.ticket());
        clock.advance(60_000);
        QueueView again = queue.status(50L, PERFORMANCE, waiting.ticket());
        QueueView elsewhere = server().status(50L, PERFORMANCE, waiting.ticket());

        assertThat(first.status()).isEqualTo(Status.ADMITTED);
        assertThat(again.passExpiresAt()).isEqualTo(first.passExpiresAt());
        assertThat(elsewhere.passExpiresAt()).isEqualTo(first.passExpiresAt());
    }

    @Test
    @DisplayName("입장권이 만료되면 같은 대기표로 다시 받지 못하고, 새로 진입하면 새 번호로 받는다")
    void expiredPassRequiresReentry() {
        fillBurst();
        QueueView waiting = queue.enter(60L, PERFORMANCE);
        clock.advance(100 + PASS_TTL.toMillis());

        assertThat(error(() -> queue.status(60L, PERFORMANCE, waiting.ticket()))).isEqualTo(ErrorCode.TICKET_QUEUE_REENTRY_REQUIRED);
        QueueView reentered = queue.enter(60L, PERFORMANCE);
        assertThat(reentered.status()).isEqualTo(Status.ADMITTED); // 한산하므로 바로 입장
        assertThat(reentered.passExpiresAt()).isEqualTo(clock.instant().plus(PASS_TTL));
    }

    @Test
    @DisplayName("한 서버에서 사용자당 차례가 안 온 번호는 2개까지다. 차례가 지나면 다시 받을 수 있다")
    void liveNumbersPerUserPerServer() {
        fillBurst();
        QueueView first = queue.enter(77L, PERFORMANCE);
        QueueView second = queue.enter(77L, PERFORMANCE);
        assertThat(second.number()).isEqualTo(first.number() + 1);
        assertThat(error(() -> queue.enter(77L, PERFORMANCE))).isEqualTo(ErrorCode.TICKET_QUEUE_TOO_MANY_WAITING);
        assertThat(queue.enter(78L, PERFORMANCE).number()).isEqualTo(second.number() + 1); // 거절은 번호를 쓰지 않는다

        clock.advance(300);
        assertThat(queue.enter(77L, PERFORMANCE)).isNotNull();
    }

    @Test
    @DisplayName("동시에 진입해도 한 서버의 번호는 겹치지 않고 빠짐없이 나간다")
    void concurrentEntriesGetDistinctNumbers() throws Exception {
        fillBurst();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<QueueView>> results = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                long user = 1_000 + i;
                results.add(pool.submit(() -> {
                    start.await();
                    return queue.enter(user, PERFORMANCE);
                }));
            }
            start.countDown();
            Set<Long> numbers = new HashSet<>();
            for (Future<QueueView> f : results) numbers.add(f.get(10, TimeUnit.SECONDS).number());
            assertThat(numbers).hasSize(200).allMatch(n -> n >= 11 && n <= 210);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("서버마다 번호표가 따로라 각 서버가 초당 R명씩, 합계로 서버 수 x R명이 들어간다")
    void eachServerHasItsOwnLine() {
        TicketQueueService other = server();
        for (long user = 1; user <= 10; user++) other.enter(user, PERFORMANCE);
        fillBurst();

        QueueView here = queue.enter(201L, PERFORMANCE);
        QueueView there = other.enter(202L, PERFORMANCE);
        assertThat(here.number()).isEqualTo(11);
        assertThat(there.number()).isEqualTo(11);
        assertThat(here.admitAt()).isEqualTo(there.admitAt());
    }

    @Test
    @DisplayName("다른 사용자·다른 회차의 대기표나 위조한 대기표로는 조회하지 못한다")
    void rejectsForeignOrForgedTicket() {
        fillBurst();
        String ticket = queue.enter(70L, PERFORMANCE).ticket();

        assertThat(error(() -> queue.status(71L, PERFORMANCE, ticket))).isEqualTo(ErrorCode.TICKET_QUEUE_TICKET_INVALID);
        assertThat(error(() -> queue.status(70L, PERFORMANCE + 1, ticket))).isEqualTo(ErrorCode.TICKET_QUEUE_TICKET_INVALID);
        assertThat(error(() -> queue.status(70L, PERFORMANCE, ticket + "x"))).isEqualTo(ErrorCode.TICKET_QUEUE_TICKET_INVALID);
        String otherKey = new TicketQueueTokens(KEY + "other").sign(new TicketQueueTokens.WaitingTicket(70, PERFORMANCE, 1, 1000, clock.millis()));
        assertThat(error(() -> queue.status(70L, PERFORMANCE, otherKey))).isEqualTo(ErrorCode.TICKET_QUEUE_TICKET_INVALID);
    }

    @Test
    @DisplayName("예매 오픈 전·마감 뒤·비공개 회차는 번호를 주지 않는다")
    void rejectsOutsideBookingWindow() {
        clock.set(OPENS.minusMillis(1));
        assertThat(error(() -> queue.enter(1L, PERFORMANCE))).isEqualTo(ErrorCode.BOOKING_NOT_OPEN);
        clock.set(OPENS.plus(Duration.ofDays(1)));
        assertThat(error(() -> queue.enter(1L, PERFORMANCE))).isEqualTo(ErrorCode.BOOKING_CLOSED);
        when(concerts.findPublishedBookingPerformance(9L)).thenReturn(Optional.empty());
        assertThat(error(() -> queue.enter(1L, 9L))).isEqualTo(ErrorCode.NOT_FOUND);
        clock.set(OPENS);
        assertThat(queue.enter(1L, PERFORMANCE).status()).isEqualTo(Status.ADMITTED); // 거절은 번호를 쓰지 않았다
    }

    @Test
    @DisplayName("예매 기간에는 이 사용자·회차의 만료 전 입장권만 통과한다")
    void requirePassChecksUserPerformanceAndExpiry() {
        String pass = queue.enter(1L, PERFORMANCE).pass();
        when(concerts.findPublishedBookingPerformance(PERFORMANCE + 1)).thenReturn(Optional.of(
                new BookingPerformance(1L, OPENS, OPENS.plus(Duration.ofDays(1)), 4)));

        queue.requirePass(1L, PERFORMANCE, pass);
        server().requirePass(1L, PERFORMANCE, pass); // 다른 서버도 같은 키로 확인한다
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE, null); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(2L, PERFORMANCE, pass); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE + 1, pass); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE, pass + "x"); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);

        clock.advance(PASS_TTL.toMillis());
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE, pass); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
    }

    @Test
    @DisplayName("예매 시작 전·마감 뒤·비공개 회차는 입장권을 확인하지 않고 각 API의 원래 오류에 맡긴다")
    void requirePassSkipsOutsideBookingWindow() {
        clock.set(OPENS.minusMillis(1));
        queue.requirePass(1L, PERFORMANCE, null);
        clock.set(OPENS.plus(Duration.ofDays(1)));
        queue.requirePass(1L, PERFORMANCE, null);
        when(concerts.findPublishedBookingPerformance(9L)).thenReturn(Optional.empty());
        queue.requirePass(1L, 9L, null);
    }

    @Test
    @DisplayName("설정 값이 틀리면 만들지 않는다")
    void rejectsInvalidSettings() {
        assertThatThrownBy(() -> new TicketQueueService(concerts, clock, KEY, 0, 1, 2, PASS_TTL, Duration.ofDays(2)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TicketQueueService(concerts, clock, "short", 10, 1, 2, PASS_TTL, Duration.ofDays(2)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TicketQueueService(concerts, clock, KEY, 10, 1, 2, PASS_TTL, PASS_TTL))
                .isInstanceOf(IllegalStateException.class);
    }

    static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(Instant start) {
            this.millis = new AtomicLong(start.toEpochMilli());
        }

        void advance(long ms) {
            millis.addAndGet(ms);
        }

        void set(Instant instant) {
            millis.set(instant.toEpochMilli());
        }

        @Override
        public long millis() {
            return millis.get();
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
