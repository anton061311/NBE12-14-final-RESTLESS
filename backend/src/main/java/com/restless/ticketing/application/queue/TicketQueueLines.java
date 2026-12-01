package com.restless.ticketing.application.queue;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 서버 한 대의 대기열 번호표 (ADR-0010 Q2). 회차마다 번호 카운터와 입장 번호 기준점을 메모리에 둔다.
 * 다른 서버와 나누지 않는다. 서버마다 초당 rate명씩 들여보내므로 모든 서버 합계가 R이다.
 *
 * <p>입장 번호는 기준점(기준 번호, 기준 시각)에서 초당 rate씩 늘어난다. 첫 기준점은 (B, 예매 오픈 시각)이라
 * 오픈 순간 앞의 B명은 바로 들어간다. 계산한 입장 번호가 "마지막 발급 번호 + B"를 넘으면 기준점을 거기로 옮긴다
 * (앞서 나가기 상한). 옮길 때 발급된 번호는 모두 이미 입장 번호 안이라 누구의 차례도 늦어지지 않는다.
 * 서버가 다시 시작되면 그 서버의 번호표는 처음부터 다시 시작한다.
 */
public final class TicketQueueLines {

    /** 진입 결과. number가 line 이하이면 바로 차례다. */
    public record Entry(long number, long line, boolean tooManyWaiting) {
    }

    private static final class Line {
        long last;
        long baseNumber;
        long baseAtMs;
        boolean based;
    }

    private final int ratePerSecond;
    private final long burst;
    private final int maxLiveNumbers;
    private final Cache<Long, Line> lines;
    private final Cache<String, Deque<Long>> liveNumbers;

    public TicketQueueLines(int ratePerSecond, int burstSeconds, int maxLiveNumbers, Duration recordTtl) {
        this.ratePerSecond = ratePerSecond;
        this.burst = (long) ratePerSecond * burstSeconds;
        this.maxLiveNumbers = maxLiveNumbers;
        this.lines = Caffeine.newBuilder().expireAfterAccess(recordTtl).build();
        this.liveNumbers = Caffeine.newBuilder().expireAfterAccess(recordTtl).maximumSize(1_000_000).build();
    }

    public Entry enter(long performanceId, long userId, long nowMs, long bookingOpensAtMs) {
        Line line = lines.get(performanceId, id -> new Line());
        Deque<Long> live = liveNumbers.get(performanceId + ":" + userId, key -> new ArrayDeque<>());
        synchronized (line) {
            if (!line.based) {
                line.baseNumber = burst;
                line.baseAtMs = bookingOpensAtMs;
                line.based = true;
            }
            long current = AdmissionLine.at(line.baseNumber, line.baseAtMs, nowMs, ratePerSecond);
            long cap = line.last + burst;
            if (current > cap) {
                line.baseNumber = cap;
                line.baseAtMs = nowMs;
                current = cap;
            }
            synchronized (live) {
                while (!live.isEmpty() && live.peekFirst() <= current) live.pollFirst();
                if (live.size() >= maxLiveNumbers) return new Entry(0, current, true);
                long number = ++line.last;
                if (number > current) live.addLast(number);
                return new Entry(number, current, false);
            }
        }
    }
}
