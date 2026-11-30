package com.restless.ticketing.application.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.BookingPerformance;
import com.restless.ticketing.application.queue.TicketQueueService.QueueView;
import com.restless.ticketing.application.queue.TicketQueueService.Status;
import com.restless.ticketing.infrastructure.TicketQueueRedisContainer;
import com.restless.ticketing.infrastructure.TicketQueueRedisStore;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("티켓팅 대기열 진입·순번 조회 (ADR-0010, Redis)")
class TicketQueueServiceTest {
    private static final String KEY = "test-signing-key-test-signing-key-0123";
    private static final long PERFORMANCE = 5;
    private static final Instant OPENS = Instant.parse("2026-12-01T03:00:00Z");
    private static final int RATE = 10; // 초당 10명, B = 10명
    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connection;

    private final MutableClock clock = new MutableClock(OPENS);
    private final ConcertQueryService concerts = mock(ConcertQueryService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private TicketQueueService queue;

    @BeforeAll
    static void connect() {
        client = RedisClient.create(TicketQueueRedisContainer.url());
        connection = client.connect();
    }

    @AfterAll
    static void disconnect() {
        connection.close();
        client.shutdown();
    }

    @BeforeEach
    void setUp() {
        connection.sync().flushall();
        when(concerts.findPublishedBookingPerformance(PERFORMANCE)).thenReturn(Optional.of(
                new BookingPerformance(1L, OPENS, OPENS.plus(Duration.ofDays(1)), 4)));
        queue = service(new TicketQueueRedisStore(connection), 64);
    }

    private TicketQueueService service(TicketQueueRedisStore store, int redisMax) {
        return new TicketQueueService(store, concerts, clock, meters, KEY, RATE, 1, 2, Duration.ofMinutes(15),
                Duration.ofDays(2), redisMax, 1);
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

    @Test
    @DisplayName("오픈 순간 몰리면 앞의 B명은 바로 입장권을 받고 나머지는 번호 순서로 초당 R명씩 들어간다")
    void burstAtOpenAdmitsBThenRate() {
        List<QueueView> views = new ArrayList<>();
        for (long user = 1; user <= 15; user++) views.add(queue.enter(user, PERFORMANCE));

        assertThat(views.subList(0, 10)).allMatch(v -> v.status() == Status.ADMITTED && v.pass() != null);
        assertThat(views.subList(10, 15)).allMatch(v -> v.status() == Status.WAITING);
        assertThat(views.subList(10, 15).stream().map(QueueView::number)).containsExactly(11L, 12L, 13L, 14L, 15L);
        assertThat(views.get(14).ahead()).isEqualTo(5);
        assertThat(views.get(14).passExpiresAt()).isNull();
        assertThat(views.get(0).passExpiresAt()).isEqualTo(OPENS.plus(Duration.ofMinutes(15)));

        clock.advance(200); // +2명
        QueueView last = queue.status(15L, PERFORMANCE, views.get(14).ticket());
        assertThat(last.status()).isEqualTo(Status.WAITING);
        assertThat(last.ahead()).isEqualTo(3);
        assertThat(queue.status(12L, PERFORMANCE, views.get(11).ticket()).status()).isEqualTo(Status.ADMITTED);

        clock.advance(300); // +5명
        QueueView admitted = queue.status(15L, PERFORMANCE, views.get(14).ticket());
        assertThat(admitted.status()).isEqualTo(Status.ADMITTED);
        assertThat(queue.tokens().readPass(admitted.pass())).hasValueSatisfying(p -> {
            assertThat(p.userId()).isEqualTo(15);
            assertThat(p.performanceId()).isEqualTo(PERFORMANCE);
            assertThat(p.expiresAtMs()).isEqualTo(clock.millis() + Duration.ofMinutes(15).toMillis());
        });
    }

    @Test
    @DisplayName("한산하던 뒤에 몰려도 입장 번호가 앞서 나가 있지 않아 앞의 B명만 바로 들어간다")
    void quietPeriodDoesNotLetLaterBurstThrough() {
        queue.enter(1L, PERFORMANCE);
        clock.advance(Duration.ofMinutes(10).toMillis()); // 계산만 하면 입장 번호가 6,000을 넘는다

        List<QueueView> burst = new ArrayList<>();
        for (long user = 101; user <= 125; user++) burst.add(queue.enter(user, PERFORMANCE));

        assertThat(burst.stream().filter(v -> v.status() == Status.ADMITTED)).hasSize(10);
        assertThat(burst.subList(0, 10)).allMatch(v -> v.status() == Status.ADMITTED);
        assertThat(burst.get(24).status()).isEqualTo(Status.WAITING);
        assertThat(burst.get(24).ahead()).isEqualTo(15);
        clock.advance(1_500);
        assertThat(queue.status(125L, PERFORMANCE, burst.get(24).ticket()).status()).isEqualTo(Status.ADMITTED);
    }

    @Test
    @DisplayName("진입할 때마다 새 번호를 받고, 차례가 안 온 번호는 사용자당 2개까지다. 차례가 지나면 다시 받을 수 있다")
    void eachEntryGetsNewNumberUpToTwoLive() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE); // B를 다 쓴다

        QueueView first = queue.enter(77L, PERFORMANCE);
        QueueView second = queue.enter(77L, PERFORMANCE);
        assertThat(first.status()).isEqualTo(Status.WAITING);
        assertThat(second.number()).isEqualTo(first.number() + 1);
        assertThat(error(() -> queue.enter(77L, PERFORMANCE))).isEqualTo(ErrorCode.TICKET_QUEUE_TOO_MANY_WAITING);
        assertThat(queue.enter(78L, PERFORMANCE).number()).isEqualTo(second.number() + 1); // 거절은 번호를 쓰지 않는다

        clock.advance(300); // 77의 두 번호에 차례가 온다
        assertThat(queue.enter(77L, PERFORMANCE).status()).isIn(Status.WAITING, Status.ADMITTED);
    }

    @Test
    @DisplayName("같은 사용자가 동시에 여러 번 진입해도 차례가 안 온 번호는 2개만 생긴다")
    void concurrentEntriesRespectLiveLimit() throws Exception {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        return queue.enter(99L, PERFORMANCE);
                    } catch (BusinessException e) {
                        return e.getErrorCode();
                    }
                }));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> f : results) outcomes.add(f.get(10, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(o -> o instanceof QueueView)).hasSize(2);
            assertThat(outcomes.stream().filter(o -> o == ErrorCode.TICKET_QUEUE_TOO_MANY_WAITING)).hasSize(6);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("유효한 입장권이 있으면 다시 진입하거나 조회해도 새 번호 없이 같은 만료 시각의 입장권을 받는다")
    void validPassIsReturnedAgain() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
        QueueView waiting = queue.enter(50L, PERFORMANCE);
        clock.advance(100);
        QueueView admitted = queue.status(50L, PERFORMANCE, waiting.ticket());
        clock.advance(60_000);

        QueueView again = queue.enter(50L, PERFORMANCE);
        assertThat(again.status()).isEqualTo(Status.ADMITTED);
        assertThat(again.passExpiresAt()).isEqualTo(admitted.passExpiresAt());
        assertThat(queue.status(50L, PERFORMANCE, waiting.ticket()).passExpiresAt()).isEqualTo(admitted.passExpiresAt());
        // 재진입·재조회는 번호를 쓰지 않았다.
        assertThat(connection.sync().get("ticketing:queue:{" + PERFORMANCE + "}:next")).isEqualTo(String.valueOf(waiting.number()));
    }

    @Test
    @DisplayName("입장권이 만료되면 같은 번호로는 다시 받지 못하고, 새로 진입하면 새 번호로 받는다")
    void expiredPassRequiresReentry() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
        QueueView waiting = queue.enter(60L, PERFORMANCE);
        clock.advance(100);
        queue.status(60L, PERFORMANCE, waiting.ticket());
        clock.advance(Duration.ofMinutes(15).toMillis());

        assertThat(error(() -> queue.status(60L, PERFORMANCE, waiting.ticket()))).isEqualTo(ErrorCode.TICKET_QUEUE_REENTRY_REQUIRED);
        QueueView reentered = queue.enter(60L, PERFORMANCE);
        assertThat(reentered.status()).isEqualTo(Status.ADMITTED); // 한산하므로 바로 입장
        assertThat(reentered.passExpiresAt()).isEqualTo(Instant.ofEpochMilli(clock.millis()).plus(Duration.ofMinutes(15)));
    }

    @Test
    @DisplayName("다른 사용자·다른 회차의 대기표나 위조한 대기표로는 조회하지 못한다")
    void rejectsForeignOrForgedTicket() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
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
        assertThat(connection.sync().keys("ticketing:queue:*")).isEmpty();
    }

    @Test
    @DisplayName("Redis가 응답하지 않으면 503 TICKET_QUEUE_UNAVAILABLE이고 실패 수를 센다. 차례 전 조회는 Redis 없이 된다")
    void redisFailureBlocksEntryButNotWaitingStatus() {
        for (long user = 1; user <= 10; user++) queue.enter(user, PERFORMANCE);
        QueueView waiting = queue.enter(80L, PERFORMANCE);
        TicketQueueRedisStore broken = mock(TicketQueueRedisStore.class);
        when(broken.enter(anyLong(), anyLong(), anyLong(), anyLong(), any())).thenThrow(new RedisCommandTimeoutException("down"));
        when(broken.claim(anyLong(), anyLong(), anyLong(), anyLong(), any())).thenThrow(new RedisCommandTimeoutException("down"));
        TicketQueueService down = service(broken, 64);

        assertThat(error(() -> down.enter(81L, PERFORMANCE))).isEqualTo(ErrorCode.TICKET_QUEUE_UNAVAILABLE);
        assertThat(down.status(80L, PERFORMANCE, waiting.ticket()).status()).isEqualTo(Status.WAITING);
        clock.advance(200);
        assertThat(error(() -> down.status(80L, PERFORMANCE, waiting.ticket()))).isEqualTo(ErrorCode.TICKET_QUEUE_UNAVAILABLE);
        assertThat(meters.counter("ticketing.queue.redis.failures").count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Redis를 부르는 동시 요청이 상한을 넘으면 기다리지 않고 503 TICKET_QUEUE_BUSY다")
    void redisConcurrencyLimitRejectsImmediately() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TicketQueueRedisStore slow = mock(TicketQueueRedisStore.class);
        when(slow.enter(anyLong(), anyLong(), anyLong(), anyLong(), any())).thenAnswer(invocation -> {
            inside.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new TicketQueueRedisStore.EnterResult(TicketQueueRedisStore.EnterKind.WAITING, 11, 10, 0);
        });
        TicketQueueService limited = service(slow, 1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<QueueView> first = pool.submit(() -> limited.enter(1L, PERFORMANCE));
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(error(() -> limited.enter(2L, PERFORMANCE))).isEqualTo(ErrorCode.TICKET_QUEUE_BUSY);
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(Status.WAITING);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("예매 기간에는 이 사용자·회차의 만료 전 입장권만 통과하고, Redis가 멈춰도 받은 입장권은 쓸 수 있다")
    void requirePassChecksUserPerformanceAndExpiry() {
        String pass = queue.enter(1L, PERFORMANCE).pass();
        when(concerts.findPublishedBookingPerformance(PERFORMANCE + 1)).thenReturn(Optional.of(
                new BookingPerformance(1L, OPENS, OPENS.plus(Duration.ofDays(1)), 4)));

        queue.requirePass(1L, PERFORMANCE, pass);
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE, null); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(2L, PERFORMANCE, pass); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE + 1, pass); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        assertThat(error(() -> { queue.requirePass(1L, PERFORMANCE, pass + "x"); return null; })).isEqualTo(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);

        TicketQueueRedisStore broken = mock(TicketQueueRedisStore.class);
        service(broken, 64).requirePass(1L, PERFORMANCE, pass);

        clock.advance(Duration.ofMinutes(15).toMillis());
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
        TicketQueueRedisStore store = mock(TicketQueueRedisStore.class);
        assertThatThrownBy(() -> new TicketQueueService(store, concerts, clock, meters, KEY, 0, 1, 2, Duration.ofMinutes(15), Duration.ofDays(2), 64, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TicketQueueService(store, concerts, clock, meters, "short", 10, 1, 2, Duration.ofMinutes(15), Duration.ofDays(2), 64, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TicketQueueService(store, concerts, clock, meters, KEY, 10, 1, 2, Duration.ofMinutes(15), Duration.ofMinutes(15), 64, 1))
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
