package com.restless.ticketing.application.queue;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.BookingPerformance;
import com.restless.ticketing.application.queue.TicketQueueTokens.Pass;
import com.restless.ticketing.application.queue.TicketQueueTokens.WaitingTicket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 티켓팅 예매 오픈 대기열 (ADR-0010 실험). {@code restless.ticketing.queue.enabled=true}일 때만 만든다.
 *
 * <p>진입은 이 서버의 메모리 번호표({@link TicketQueueLines})에서 번호를 받고 서명된 대기표를 준다. 순번 조회와 입장권은
 * 대기표만으로 계산하므로 어느 서버에서 불러도 되고 저장소를 쓰지 않는다. 입장권은 차례가 온 시각부터 pass-ttl 동안 유효하다.
 * 같은 대기표는 언제 다시 내도 같은 만료 시각이라 만료 뒤 같은 번호로 다시 받을 수 없다. 회차 정보는 서버마다 1초 캐시한다.
 */
@Service
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
public class TicketQueueService {

    /** 차례까지 남은 시간을 조회 간격으로 쓰되 이 범위로 묶는다. 화면은 대기표 값으로 남은 인원을 스스로 줄여 보여 준다. */
    static final long MIN_POLL_MS = 500;
    static final long MAX_POLL_MS = 30_000;

    public enum Status { WAITING, ADMITTED }

    /** WAITING이면 ticket·number·ahead·admitAt·pollAfterMs, ADMITTED면 pass·passExpiresAt이 있다. */
    public record QueueView(Status status, String ticket, Long number, Long ahead, Instant admitAt, Long pollAfterMs,
                            String pass, Instant passExpiresAt) {
    }

    private final TicketQueueLines lines;
    private final TicketQueueTokens tokens;
    private final ConcertQueryService concerts;
    private final Clock clock;
    private final int ratePerSecond;
    private final long passTtlMs;
    private final Cache<Long, Optional<BookingPerformance>> performances;

    public TicketQueueService(ConcertQueryService concerts, Clock clock,
                              @Value("${restless.ticketing.queue.signing-key:}") String signingKey,
                              @Value("${restless.ticketing.queue.admit-rate-per-server:50}") int ratePerSecond,
                              @Value("${restless.ticketing.queue.burst-seconds:1}") int burstSeconds,
                              @Value("${restless.ticketing.queue.max-live-numbers:2}") int maxLiveNumbers,
                              @Value("${restless.ticketing.queue.pass-ttl:15m}") Duration passTtl,
                              @Value("${restless.ticketing.queue.record-ttl:2d}") Duration recordTtl) {
        if (ratePerSecond < 1 || burstSeconds < 0 || maxLiveNumbers < 1
                || passTtl.isNegative() || passTtl.isZero() || recordTtl.compareTo(passTtl) <= 0) {
            throw new IllegalStateException("invalid restless.ticketing.queue settings");
        }
        this.tokens = new TicketQueueTokens(signingKey);
        this.lines = new TicketQueueLines(ratePerSecond, burstSeconds, maxLiveNumbers, recordTtl);
        this.concerts = concerts;
        this.clock = clock;
        this.ratePerSecond = ratePerSecond;
        this.passTtlMs = passTtl.toMillis();
        this.performances = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(1)).maximumSize(10_000).build();
    }

    /** 입장권 확인용. */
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
        TicketQueueLines.Entry entry = lines.enter(performanceId, userId, now, performance.bookingOpensAt().toEpochMilli());
        if (entry.tooManyWaiting()) {
            throw new BusinessException(ErrorCode.TICKET_QUEUE_TOO_MANY_WAITING);
        }
        return view(new WaitingTicket(userId, performanceId, entry.number(), entry.line(), now), now);
    }

    public QueueView status(Long userId, Long performanceId, String ticketToken) {
        validateIds(userId, performanceId);
        WaitingTicket ticket = tokens.readTicket(ticketToken)
                .filter(t -> t.userId() == userId && t.performanceId() == performanceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_QUEUE_TICKET_INVALID));
        return view(ticket, clock.millis());
    }

    /**
     * 좌석 조회 3개와 새 선점 앞에서 부른다(ADR-0010 Q4). 예매 기간 안이면 이 사용자·회차의 만료 전 입장권이 있어야 한다.
     * 예매 기간 밖이거나 공개 회차가 아니면 확인하지 않고 각 API의 기존 오류(오픈 전, 마감, 404)에 맡긴다.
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

    private QueueView view(WaitingTicket ticket, long now) {
        long admitAt = AdmissionLine.admitAtMs(ticket.number(), ticket.lineAtEntry(), ticket.enteredAtMs(), ratePerSecond);
        if (now < admitAt) {
            long line = AdmissionLine.at(ticket.lineAtEntry(), ticket.enteredAtMs(), now, ratePerSecond);
            long poll = Math.min(MAX_POLL_MS, Math.max(MIN_POLL_MS, admitAt - now));
            return new QueueView(Status.WAITING, tokens.sign(ticket), ticket.number(), Math.max(1, ticket.number() - line),
                    Instant.ofEpochMilli(admitAt), poll, null, null);
        }
        long expiresAt = admitAt + passTtlMs;
        if (now >= expiresAt) {
            throw new BusinessException(ErrorCode.TICKET_QUEUE_REENTRY_REQUIRED);
        }
        String pass = tokens.sign(new Pass(ticket.userId(), ticket.performanceId(), expiresAt));
        return new QueueView(Status.ADMITTED, null, null, null, null, null, pass, Instant.ofEpochMilli(expiresAt));
    }

    private static void validateIds(Long userId, Long performanceId) {
        if (userId == null || userId <= 0 || performanceId == null || performanceId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }
}
