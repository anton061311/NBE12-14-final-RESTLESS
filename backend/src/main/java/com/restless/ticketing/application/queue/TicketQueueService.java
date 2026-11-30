package com.restless.ticketing.application.queue;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.BookingPerformance;
import com.restless.ticketing.application.queue.TicketQueueTokens.Pass;
import com.restless.ticketing.application.queue.TicketQueueTokens.WaitingTicket;
import com.restless.ticketing.infrastructure.TicketQueueRedisStore;
import com.restless.ticketing.infrastructure.TicketQueueRedisStore.EnterResult;
import com.restless.ticketing.infrastructure.TicketQueueRedisStore.Limits;
import io.lettuce.core.RedisException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 티켓팅 예매 오픈 대기열 (ADR-0010 실험). {@code restless.ticketing.queue.enabled=true}일 때만 만든다.
 *
 * <p>진입은 Redis에서 번호를 받고 서명된 대기표를 준다. 순번 조회는 대기표만으로 계산하고, 차례가 왔을 때만
 * Redis에 입장권 발급을 기록한다. 이 클래스는 DB 트랜잭션을 열지 않는다. 회차 정보는 서버마다 1초 캐시한다.
 * Redis 장애는 503 TICKET_QUEUE_UNAVAILABLE(Q6 막는다), Redis를 부르는 동시 요청이 상한을 넘으면 503 TICKET_QUEUE_BUSY다.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
public class TicketQueueService {

    public enum Status { WAITING, ADMITTED }

    /** WAITING이면 ticket·number·ahead·pollAfterMs, ADMITTED면 pass·passExpiresAt이 있다. */
    public record QueueView(Status status, String ticket, Long number, Long ahead, Long pollAfterMs,
                            String pass, Instant passExpiresAt) {
        static QueueView waiting(String ticket, long number, long ahead, long pollAfterMs) {
            return new QueueView(Status.WAITING, ticket, number, ahead, pollAfterMs, null, null);
        }

        static QueueView admitted(String pass, long expiresAtMs) {
            return new QueueView(Status.ADMITTED, null, null, null, null, pass, Instant.ofEpochMilli(expiresAtMs));
        }
    }

    private final TicketQueueRedisStore store;
    private final TicketQueueTokens tokens;
    private final ConcertQueryService concerts;
    private final Clock clock;
    private final Limits limits;
    private final Semaphore redisPermits;
    private final int retryAfterSeconds;
    private final Cache<Long, Optional<BookingPerformance>> performances;
    private final Counter redisFailures;

    public TicketQueueService(TicketQueueRedisStore store, ConcertQueryService concerts, Clock clock, MeterRegistry meters,
                              @Value("${restless.ticketing.queue.signing-key:}") String signingKey,
                              @Value("${restless.ticketing.queue.admit-rate-per-second:200}") int ratePerSecond,
                              @Value("${restless.ticketing.queue.burst-seconds:1}") int burstSeconds,
                              @Value("${restless.ticketing.queue.max-live-numbers:2}") int maxLiveNumbers,
                              @Value("${restless.ticketing.queue.pass-ttl:15m}") Duration passTtl,
                              @Value("${restless.ticketing.queue.record-ttl:2d}") Duration recordTtl,
                              @Value("${restless.ticketing.queue.concurrency.redis-max:64}") int redisMax,
                              @Value("${restless.ticketing.queue.concurrency.retry-after-seconds:1}") int retryAfterSeconds) {
        if (ratePerSecond < 1 || burstSeconds < 0 || maxLiveNumbers < 1 || redisMax < 1 || retryAfterSeconds < 1
                || passTtl.isNegative() || passTtl.isZero() || recordTtl.compareTo(passTtl) <= 0) {
            throw new IllegalStateException("invalid restless.ticketing.queue settings");
        }
        this.store = store;
        this.tokens = new TicketQueueTokens(signingKey);
        this.concerts = concerts;
        this.clock = clock;
        this.limits = new Limits(ratePerSecond, (long) ratePerSecond * burstSeconds, maxLiveNumbers,
                passTtl.toMillis(), recordTtl.toMillis());
        this.redisPermits = new Semaphore(redisMax);
        this.retryAfterSeconds = retryAfterSeconds;
        this.performances = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(1)).maximumSize(10_000).build();
        this.redisFailures = Counter.builder("ticketing.queue.redis.failures").register(meters);
    }

    /** 입장권 확인용. 좌석 조회·선점의 검사(다음 단계)도 같은 키를 쓴다. */
    public TicketQueueTokens tokens() {
        return tokens;
    }

    public QueueView enter(Long userId, Long performanceId) {
        validateIds(userId, performanceId);
        BookingPerformance performance = performances.get(performanceId, concerts::findPublishedBookingPerformance)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다."));
        long now = clock.millis();
        if (now < performance.bookingOpensAt().toEpochMilli()) {
            throw new BusinessException(ErrorCode.BOOKING_NOT_OPEN, Map.of("bookingOpensAt", performance.bookingOpensAt()));
        }
        if (now >= performance.bookingClosesAt().toEpochMilli()) {
            throw new BusinessException(ErrorCode.BOOKING_CLOSED);
        }
        EnterResult r = withRedis(() -> store.enter(performanceId, userId, now, performance.bookingOpensAt().toEpochMilli(), limits));
        return switch (r.kind()) {
            case ADMITTED -> QueueView.admitted(tokens.sign(new Pass(userId, performanceId, r.passExpiresAtMs())), r.passExpiresAtMs());
            case TOO_MANY_WAITING -> throw new BusinessException(ErrorCode.TICKET_QUEUE_TOO_MANY_WAITING);
            case WAITING -> waiting(new WaitingTicket(userId, performanceId, r.number(), r.line(), now), now);
        };
    }

    /**
     * 좌석 조회 3개와 새 선점 앞에서 부른다(ADR-0010 Q4). 예매 기간 안이면 이 사용자·회차의 만료 전 입장권이 있어야 한다.
     * 예매 기간 밖이거나 공개 회차가 아니면 확인하지 않고 각 API의 기존 오류(오픈 전, 마감, 404)에 맡긴다.
     * 서명과 시각만 보므로 Redis가 멈춰도 이미 받은 입장권은 쓸 수 있다(Q6).
     */
    public void requirePass(Long userId, Long performanceId, String passToken) {
        if (performanceId == null || performanceId <= 0) return;
        Optional<BookingPerformance> performance = performances.get(performanceId, concerts::findPublishedBookingPerformance);
        long now = clock.millis();
        if (performance.isEmpty() || now < performance.get().bookingOpensAt().toEpochMilli()
                || now >= performance.get().bookingClosesAt().toEpochMilli()) {
            return;
        }
        boolean valid = userId != null && tokens.readPass(passToken)
                .filter(p -> p.userId() == userId && p.performanceId() == performanceId && p.expiresAtMs() > now)
                .isPresent();
        if (!valid) {
            throw new BusinessException(ErrorCode.TICKET_QUEUE_ADMISSION_REQUIRED);
        }
    }

    public QueueView status(Long userId, Long performanceId, String ticketToken) {
        validateIds(userId, performanceId);
        WaitingTicket ticket = tokens.readTicket(ticketToken)
                .filter(t -> t.userId() == userId && t.performanceId() == performanceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_QUEUE_TICKET_INVALID));
        long now = clock.millis();
        long line = AdmissionLine.at(ticket.lineAtEntry(), ticket.enteredAtMs(), now, limits.ratePerSecond());
        if (ticket.number() > line) {
            return waiting(ticket, now);
        }
        long expiresAt = withRedis(() -> store.claim(performanceId, userId, ticket.number(), now, limits));
        if (expiresAt == 0) {
            throw new BusinessException(ErrorCode.TICKET_QUEUE_REENTRY_REQUIRED);
        }
        return QueueView.admitted(tokens.sign(new Pass(userId, performanceId, expiresAt)), expiresAt);
    }

    private QueueView waiting(WaitingTicket ticket, long now) {
        long line = AdmissionLine.at(ticket.lineAtEntry(), ticket.enteredAtMs(), now, limits.ratePerSecond());
        long ahead = Math.max(1, ticket.number() - line);
        return QueueView.waiting(tokens.sign(ticket), ticket.number(), ahead, AdmissionLine.pollAfterMs(ahead, limits.ratePerSecond()));
    }

    private <T> T withRedis(Supplier<T> call) {
        if (!redisPermits.tryAcquire()) {
            throw new BusinessException(ErrorCode.TICKET_QUEUE_BUSY, Map.of("retryAfterSeconds", retryAfterSeconds));
        }
        try {
            return call.get();
        } catch (RedisException e) {
            redisFailures.increment();
            log.warn("ticketing queue redis call failed: {}", e.toString());
            throw new BusinessException(ErrorCode.TICKET_QUEUE_UNAVAILABLE, Map.of("retryAfterSeconds", retryAfterSeconds));
        } finally {
            redisPermits.release();
        }
    }

    private static void validateIds(Long userId, Long performanceId) {
        if (userId == null || userId <= 0 || performanceId == null || performanceId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }
}
