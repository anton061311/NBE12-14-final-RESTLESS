package com.restless.ticketing.api;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import java.util.function.Function;
import com.restless.ticketing.application.TicketSeatQueryService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.zip.GZIPOutputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 회차별 좌석 조회 응답을 완성된 바이트(JSON, gzip)로 짧게 공유한다 (ADR-0008, #542).
 * 좌석 상태 갱신({@code /seats/status}) 응답도 같은 방식으로 따로 공유한다 (ADR-0009, #562).
 *
 * <p>응답에는 사용자별 값이 없다. 같은 회차를 유효 시간(기본 0.5초) 안에 찾는 요청은 같은 바이트를 받는다.
 * 같은 회차를 동시에 처음 찾는 요청은 한 번만 계산한다. 계산 실패(없는 회차, 비공개 공연 포함)는 기억하지 않는다.
 * 좌석 상태가 바뀌어도 바로 버리지 않고 유효 시간으로만 따라간다. 선점은 이 응답을 보지 않고 좌석을 잠근 뒤 다시 검증한다.
 */
@Component
public class TicketSeatResponseCache {
    static final int MAXIMUM_PERFORMANCES = 64;

    /** json은 HTTP 응답 본문 그대로, gzip은 그 본문을 압축한 바이트다. */
    public record SeatResponse(byte[] json, byte[] gzip) { }

    private final TicketSeatQueryService seats;
    private final JsonMapper json;
    private final boolean enabled;
    private record TimedResponse(SeatResponse response, long startedAt) { }

    private final Cache<Long, TimedResponse> responses;
    private final Cache<Long, TimedResponse> states;
    private final Ticker ticker;
    private final long ttlNanos;

    @Autowired
    public TicketSeatResponseCache(TicketSeatQueryService seats, JsonMapper json, MeterRegistry registry,
            @Value("${restless.ticketing.seat-response-cache.enabled:true}") boolean enabled,
            @Value("${restless.ticketing.seat-response-cache.ttl:500ms}") Duration ttl) {
        this(seats, json, registry, enabled, ttl, Ticker.systemTicker());
    }

    TicketSeatResponseCache(TicketSeatQueryService seats, JsonMapper json, MeterRegistry registry,
                            boolean enabled, Duration ttl, Ticker ticker) {
        if (ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofMillis(500)) > 0) {
            throw new IllegalArgumentException("restless.ticketing.seat-response-cache.ttl must be between 0 and 500ms");
        }
        this.seats = seats;
        this.json = json;
        this.enabled = enabled;
        this.ticker = ticker;
        this.ttlNanos = ttl.toNanos();
        this.responses = newCache(ttl, ticker);
        this.states = newCache(ttl, ticker);
        CaffeineCacheMetrics.monitor(registry, responses, "ticketing.seat_response");
        CaffeineCacheMetrics.monitor(registry, states, "ticketing.seat_status_response");
    }

    private static Cache<Long, TimedResponse> newCache(Duration ttl, Ticker ticker) {
        return Caffeine.newBuilder()
                .maximumSize(MAXIMUM_PERFORMANCES)
                .expireAfterWrite(ttl)
                .ticker(ticker)
                .recordStats()
                .build();
    }

    public boolean enabled() {
        return enabled;
    }

    /** 꺼져 있으면 호출하지 않는다. 없는 회차·비공개 공연은 기존 예외가 그대로 나간다. */
    public SeatResponse get(Long performanceId) {
        return getFresh(responses, performanceId, this::render);
    }

    /** 좌석 상태 갱신 응답. 꺼져 있으면 호출하지 않는다. 없는 회차는 기존 예외가 그대로 나간다. */
    public SeatResponse getStates(Long performanceId) {
        return getFresh(states, performanceId, this::renderStates);
    }

    private SeatResponse getFresh(Cache<Long, TimedResponse> cache, Long performanceId,
                                  Function<Long, SeatResponse> loader) {
        for (int attempt = 0; attempt < 3; attempt++) {
            TimedResponse entry = cache.get(performanceId, id -> {
                long startedAt = ticker.read();
                return new TimedResponse(loader.apply(id), startedAt);
            });
            long age = ticker.read() - entry.startedAt();
            if (age >= 0 && age < ttlNanos) return entry.response();
            cache.asMap().remove(performanceId, entry);
        }
        throw new BusinessException(ErrorCode.SERVER_BUSY);
    }

    private SeatResponse render(Long performanceId) {
        byte[] body = json.writeValueAsBytes(seats.getSeats(performanceId));
        return new SeatResponse(body, gzip(body));
    }

    private SeatResponse renderStates(Long performanceId) {
        byte[] body = json.writeValueAsBytes(seats.getSeatStates(performanceId));
        return new SeatResponse(body, gzip(body));
    }

    private static byte[] gzip(byte[] body) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(body.length / 4 + 64);
        try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
            gzip.write(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buffer.toByteArray();
    }
}
