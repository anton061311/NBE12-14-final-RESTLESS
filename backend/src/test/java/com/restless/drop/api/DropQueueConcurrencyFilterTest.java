package com.restless.drop.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.restless.common.error.ErrorCode;
import com.restless.common.ratelimit.RateLimitProperties;
import com.restless.drop.application.DropQueueConcurrencyLimiter;
import com.restless.drop.application.DropQueueConcurrencyLimiter.Kind;
import com.restless.drop.application.DropEntryDemandCache;
import com.restless.drop.application.DropQueueSettings;
import com.restless.drop.application.DropSoldOutCache;
import com.restless.drop.domain.Drop;
import com.restless.drop.infrastructure.DropInventoryRepository;
import com.restless.drop.infrastructure.DropQueueEntryRepository;
import com.restless.drop.infrastructure.DropRepository;
import java.util.Optional;
import java.util.List;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.web.filter.ServerHttpObservationFilter;

@DisplayName("대기열 동시 처리 상한 필터 (#390, #477)")
class DropQueueConcurrencyFilterTest {
    private static final String ENTRIES = "/api/drops/1/queue/entries";
    private static final String ME = "/api/drops/1/queue/me";
    private static final RateLimitProperties.Rule RULE = new RateLimitProperties.Rule(5, Duration.ofSeconds(10));
    private static final RateLimitProperties LIMITS = new RateLimitProperties(true, 100, Duration.ofMinutes(2),
            RULE, RULE, RULE, RULE, new RateLimitProperties.Rule(5, Duration.ofSeconds(1)), RULE);
    private static final Instant NOW = Instant.parse("2026-11-26T05:00:00Z");
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final DropQueueConcurrencyLimiter limiter = new DropQueueConcurrencyLimiter(1, 1, 3, 1, LIMITS, registry);
    private final DropInventoryRepository inventories = mock(DropInventoryRepository.class);
    private final DropRepository drops = mock(DropRepository.class);
    private final DropSoldOutCache soldOut =
            new DropSoldOutCache(inventories, drops, Clock.fixed(NOW, ZoneOffset.UTC), registry, Duration.ofSeconds(1));
    private final DropQueueEntryRepository entries = mock(DropQueueEntryRepository.class);
    private final DropEntryDemandCache demand = new DropEntryDemandCache(entries, drops,
            new DropQueueSettings(Duration.ofSeconds(40), null, Duration.ofMinutes(5), 100),
            Clock.fixed(NOW, ZoneOffset.UTC), registry, 1.2, Duration.ofSeconds(1));
    private final DropQueueConcurrencyFilter filter =
            new DropQueueConcurrencyFilter(limiter, soldOut, demand, Clock.fixed(NOW, ZoneOffset.UTC));

    private void markSoldOut(long dropId) {
        Drop drop = mock(Drop.class);
        when(drop.isOnSale(any())).thenReturn(true);
        when(drop.getClosesAt()).thenReturn(NOW.plusSeconds(3600));
        when(drops.findById(dropId)).thenReturn(Optional.of(drop));
        when(inventories.activeStockOfDrop(dropId)).thenReturn(List.<Object[]>of(new Object[] {3L, 0L}));
        soldOut.observeVariantSoldOut(dropId);
    }

    private static MockHttpServletRequest request(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    /** 다음 필터에 들어간 동안의 허용치를 기록한다. */
    private FilterChain recording(Kind kind, AtomicInteger seen) {
        return (req, res) -> seen.set(limiter.available(kind));
    }

    @Test
    @DisplayName("허용치를 쥔 동안 다음 필터로 넘기고, 끝나면 돌려준다")
    void holdsPermitDuringChainAndReleases() throws Exception {
        AtomicInteger during = new AtomicInteger(-1);
        filter.doFilter(request("POST", ENTRIES), new MockHttpServletResponse(), recording(Kind.ENTRY, during));
        assertThat(during.get()).isZero();
        assertThat(limiter.available(Kind.ENTRY)).isEqualTo(1);
    }

    @Test
    @DisplayName("상한을 넘으면 다음 필터를 부르지 않고 공통 오류 형식의 503과 Retry-After를 쓴다")
    void rejectsBeforeChainAboveLimit() throws Exception {
        limiter.tryAcquire(Kind.STATUS);
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request("GET", ME), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getContentType()).startsWith("application/json");
        JsonNode body = JsonMapper.builder().build().readTree(response.getContentAsByteArray());
        assertThat(body.get("code").asString()).isEqualTo("DROP_QUEUE_BUSY");
        assertThat(body.get("message").asString()).isEqualTo(ErrorCode.DROP_QUEUE_BUSY.getMessage());
        assertThat(body.get("details").isNull()).isTrue();
        assertThat(body.has("traceId")).isTrue();
        assertThat(body.get("timestamp").asString()).isEqualTo("2026-11-26T05:00:00Z");
        assertThat(response.getContentLength()).isEqualTo(response.getContentAsByteArray().length);
        assertThat(registry.counter("drop.queue.busy", "kind", "status").count()).isEqualTo(1.0);

        // 거절된 요청은 남의 허용치를 돌려주지 않는다.
        assertThat(limiter.available(Kind.STATUS)).isZero();
    }

    @Test
    @DisplayName("진입은 진입 Retry-After를 쓰고 조회 허용치와 따로 센다")
    void entryUsesItsOwnPermitAndRetryAfter() throws Exception {
        limiter.tryAcquire(Kind.ENTRY);
        var response = new MockHttpServletResponse();
        filter.doFilter(request("POST", ENTRIES), response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("3");

        var status = new MockHttpServletResponse();
        filter.doFilter(request("HEAD", ME), status, new MockFilterChain());
        assertThat(status.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("다음 필터가 예외로 끝나도 허용치가 새지 않는다")
    void exceptionDoesNotLeakPermit() {
        FilterChain failing = (req, res) -> { throw new IllegalStateException("boom"); };
        assertThatThrownBy(() -> filter.doFilter(request("GET", ME), new MockHttpServletResponse(), failing))
                .isInstanceOf(IllegalStateException.class);
        assertThat(limiter.available(Kind.STATUS)).isEqualTo(1);
    }

    @Test
    @DisplayName("인코딩과 세미콜론으로 경로를 바꿔도 같은 상한을 받는다")
    void encodedPathsAreLimited() throws Exception {
        limiter.tryAcquire(Kind.ENTRY);
        for (String uri : new String[] {"/api/drops/1/queue/%65ntries", "/api/drops/1;x=1/queue/entries",
                "/api/drop%73/1/queue/entries", "/%61pi/drops/1/queue/entries", "/api/%64rops/1/queue/entries"}) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request("POST", uri), response, new MockFilterChain());
            assertThat(response.getStatus()).as(uri).isEqualTo(503);
        }
    }

    @Test
    @DisplayName("인코딩한 접두어로 조회해도 같은 상한을 받는다 (#477 검증 D1)")
    void encodedPrefixStatusIsLimited() throws Exception {
        limiter.tryAcquire(Kind.STATUS);
        for (String method : new String[] {"GET", "HEAD"}) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request(method, "/%61pi/drops/1/queue/me"), response, new MockFilterChain());
            assertThat(response.getStatus()).as(method).isEqualTo(503);
        }
    }

    @Test
    @DisplayName("거절할 때 HTTP 관측의 경로 패턴을 채워 uri 태그가 UNKNOWN이 되지 않게 한다")
    void rejectionSetsObservedPathPattern() throws Exception {
        limiter.tryAcquire(Kind.ENTRY);
        var request = request("POST", ENTRIES);
        var response = new MockHttpServletResponse();
        var context = new ServerRequestObservationContext(request, response);
        request.setAttribute(ServerHttpObservationFilter.CURRENT_OBSERVATION_CONTEXT_ATTRIBUTE, context);
        filter.doFilter(request, response, new MockFilterChain());
        assertThat(context.getPathPattern()).isEqualTo("/api/drops/{dropId}/queue/entries");
    }

    @Test
    @DisplayName("품절 드롭의 진입은 허용치를 쓰지 않고 다음 필터도 부르지 않고 409 DROP_SOLD_OUT을 쓴다 (#481)")
    void soldOutDropEntryIsRejectedBeforePermit() throws Exception {
        markSoldOut(1L);
        var request = request("POST", ENTRIES);
        var response = new MockHttpServletResponse();
        var context = new ServerRequestObservationContext(request, response);
        request.setAttribute(ServerHttpObservationFilter.CURRENT_OBSERVATION_CONTEXT_ATTRIBUTE, context);
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getHeader("Retry-After")).isNull();
        JsonNode body = JsonMapper.builder().build().readTree(response.getContentAsByteArray());
        assertThat(body.get("code").asString()).isEqualTo("DROP_SOLD_OUT");
        assertThat(body.get("message").asString()).isEqualTo(ErrorCode.DROP_SOLD_OUT.getMessage());
        assertThat(body.get("details").isNull()).isTrue();
        assertThat(body.get("timestamp").asString()).isEqualTo("2026-11-26T05:00:00Z");
        assertThat(response.getContentLength()).isEqualTo(response.getContentAsByteArray().length);
        assertThat(context.getPathPattern()).isEqualTo("/api/drops/{dropId}/queue/entries");
        assertThat(limiter.available(Kind.ENTRY)).isEqualTo(1);
        assertThat(registry.counter("drop.queue.soldout.fast").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("판매 중 SKU가 모두 대기와 허가로 재고 x 배수를 넘으면 진입은 허용치를 쓰지 않고 409다 (#660)")
    void demandClosedDropEntryIsRejectedBeforePermit() throws Exception {
        Drop drop = mock(Drop.class);
        when(drop.isOnSale(any())).thenReturn(true);
        when(drop.getClosesAt()).thenReturn(NOW.plusSeconds(3600));
        when(drops.findById(1L)).thenReturn(Optional.of(drop));
        // SKU 10: available 10, waiting 9 + admitted 4 = 13 > 12. SKU 11: sold out.
        when(entries.entryDemandOfDrop(any(), any(), any())).thenReturn(List.<Object[]>of(
                new Object[] {10L, 10L, 9L, 4L}, new Object[] {11L, 0L, 0L, 0L}));
        assertThat(demand.admits(1L, 10L, 10)).isFalse();

        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request("POST", ENTRIES), response, chain);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(409);
        JsonNode body = JsonMapper.builder().build().readTree(response.getContentAsByteArray());
        assertThat(body.get("code").asString()).isEqualTo("DROP_SOLD_OUT");
        assertThat(limiter.available(Kind.ENTRY)).isEqualTo(1);

        var poll = new MockFilterChain();
        filter.doFilter(request("GET", ME), new MockHttpServletResponse(), poll);
        assertThat(poll.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("허용치가 가득 차 있어도 품절 드롭의 진입은 503이 아니라 409다")
    void soldOutWinsOverBusy() throws Exception {
        markSoldOut(1L);
        limiter.tryAcquire(Kind.ENTRY);
        var response = new MockHttpServletResponse();
        filter.doFilter(request("POST", "/api/drop%73/1/queue/entries"), response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(409);
    }

    @Test
    @DisplayName("품절 표시는 진입에만 쓰고, 상태 조회와 다른 드롭, 숫자가 아닌 dropId는 기존 경로로 보낸다")
    void soldOutOnlyAffectsThatDropsEntry() throws Exception {
        markSoldOut(1L);
        String[][] cases = {{"GET", ME}, {"HEAD", ME}, {"POST", "/api/drops/2/queue/entries"},
                {"POST", "/api/drops/abc/queue/entries"}, {"POST", "/api/drops/1/reservations"}};
        for (String[] c : cases) {
            var chain = new MockFilterChain();
            filter.doFilter(request(c[0], c[1]), new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(c[0] + " " + c[1]).isNotNull();
        }
    }

    @Test
    @DisplayName("재고 점유, 결제, 다른 메서드와 다른 깊이의 경로는 상한과 무관하다")
    void otherPathsAreNotLimited() throws Exception {
        limiter.tryAcquire(Kind.ENTRY);
        limiter.tryAcquire(Kind.STATUS);
        String[][] cases = {{"POST", "/api/drops/1/reservations"}, {"POST", "/api/drops/1/reservations/2/cancel"},
                {"POST", "/api/payments/confirm"}, {"GET", "/api/drops/1"}, {"POST", ME}, {"GET", ENTRIES},
                {"DELETE", ENTRIES}, {"POST", "/api/drops//queue/entries"}, {"POST", "/api/drops/1/2/queue/entries"}};
        for (String[] c : cases) {
            var chain = new MockFilterChain();
            filter.doFilter(request(c[0], c[1]), new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(c[0] + " " + c[1]).isNotNull();
        }
    }
}
