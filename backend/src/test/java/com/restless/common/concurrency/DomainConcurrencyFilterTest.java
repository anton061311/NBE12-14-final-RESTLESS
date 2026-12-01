package com.restless.common.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.restless.common.concurrency.DomainConcurrencyProperties.Domain;
import com.restless.common.concurrency.DomainConcurrencyProperties.Limit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class DomainConcurrencyFilterTest {
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void shutdown() {
        executor.shutdownNow();
    }

    private DomainConcurrencyFilter filter(Map<Domain, Limit> limits) {
        return new DomainConcurrencyFilter(new DomainConcurrencyProperties(true, limits), JsonMapper.builder().build(),
                Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC), registry);
    }

    private static MockHttpServletRequest get(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setRequestURI(uri);
        return request;
    }

    @Test
    void classifiesByPathPrefixAndSkipsStreamsAndSharedPaths() {
        assertThat(DomainConcurrencyFilter.classify("/api/auctions/7/bids")).isEqualTo(Domain.AUCTION);
        assertThat(DomainConcurrencyFilter.classify("/api/auctions")).isEqualTo(Domain.AUCTION);
        assertThat(DomainConcurrencyFilter.classify("/api/auctions/7/stream")).isNull();
        assertThat(DomainConcurrencyFilter.classify("/api/fan-meetings/3/applications")).isEqualTo(Domain.FANMEETING);
        assertThat(DomainConcurrencyFilter.classify("/api/performances/1/seats")).isEqualTo(Domain.TICKETING);
        assertThat(DomainConcurrencyFilter.classify("/api/ticket-reservations")).isEqualTo(Domain.TICKETING);
        assertThat(DomainConcurrencyFilter.classify("/api/tickets/9")).isEqualTo(Domain.TICKETING);
        assertThat(DomainConcurrencyFilter.classify("/api/drops/5/reservations")).isEqualTo(Domain.DROP);
        assertThat(DomainConcurrencyFilter.classify("/api/payments/1/confirm")).isNull();
        assertThat(DomainConcurrencyFilter.classify("/api/auth/login")).isNull();
        assertThat(DomainConcurrencyFilter.classify("/api/admin/drops")).isNull();
    }

    @Test
    void fullDomainRejectsWith503BeforeChainWhileOtherDomainStillRuns() throws Exception {
        DomainConcurrencyFilter filter = filter(Map.of(
                Domain.AUCTION, new Limit(1, 0, Duration.ZERO),
                Domain.FANMEETING, new Limit(1, 0, Duration.ZERO)));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Future<?> holder = executor.submit(() -> {
            filter.doFilter(get("/api/auctions/1/bids"), new MockHttpServletResponse(), (req, res) -> {
                entered.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            return null;
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicInteger calls = new AtomicInteger();
        FilterChain counting = (req, res) -> calls.incrementAndGet();
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(get("/api/auctions/1/bids"), rejected, counting);
        assertThat(rejected.getStatus()).isEqualTo(503);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
        assertThat(rejected.getContentAsString()).contains("\"code\":\"SERVER_BUSY\"");
        assertThat(calls).hasValue(0);

        MockHttpServletResponse other = new MockHttpServletResponse();
        filter.doFilter(get("/api/fan-meetings/1/applications"), other, counting);
        assertThat(other.getStatus()).isEqualTo(200);
        assertThat(calls).hasValue(1);
        assertThat(registry.get("restless.concurrency.rejected").tag("domain", "auction").counter().count())
                .isEqualTo(1.0);

        finish.countDown();
        holder.get(5, TimeUnit.SECONDS);
        filter.doFilter(get("/api/auctions/1/bids"), new MockHttpServletResponse(), counting);
        assertThat(calls).hasValue(2);
    }

    @Test
    void waiterGetsSlotWhenReleasedWithinMaxWait() throws Exception {
        DomainConcurrencyFilter filter = filter(Map.of(Domain.DROP, new Limit(1, 1, Duration.ofSeconds(5))));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Future<?> holder = executor.submit(() -> {
            filter.doFilter(get("/api/drops/1/reservations"), new MockHttpServletResponse(), (req, res) -> {
                entered.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            return null;
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        MockHttpServletResponse waiterResponse = new MockHttpServletResponse();
        AtomicInteger calls = new AtomicInteger();
        Future<?> waiter = executor.submit(() -> {
            filter.doFilter(get("/api/drops/1/reservations"), waiterResponse, (req, res) -> calls.incrementAndGet());
            return null;
        });
        Thread.sleep(100);
        finish.countDown();
        holder.get(5, TimeUnit.SECONDS);
        waiter.get(5, TimeUnit.SECONDS);
        assertThat(waiterResponse.getStatus()).isEqualTo(200);
        assertThat(calls).hasValue(1);
    }

    @Test
    void permitIsReturnedWhenHandlerThrows() throws Exception {
        DomainConcurrencyFilter filter = filter(Map.of(Domain.TICKETING, new Limit(1, 0, Duration.ZERO)));
        assertThatThrownBy(() -> filter.doFilter(get("/api/tickets/1"), new MockHttpServletResponse(),
                (req, res) -> { throw new IllegalStateException("boom"); }))
                .hasMessage("boom");
        MockHttpServletResponse next = new MockHttpServletResponse();
        filter.doFilter(get("/api/tickets/1"), next, (req, res) -> { });
        assertThat(next.getStatus()).isEqualTo(200);
    }

    @Test
    void bindsLowercaseDomainKeysFromProperties() {
        var source = new MapConfigurationPropertySource(Map.of(
                "restless.concurrency.enabled", "true",
                "restless.concurrency.limits.auction.max-concurrent", "4",
                "restless.concurrency.limits.auction.max-waiting", "16",
                "restless.concurrency.limits.auction.max-wait", "200ms"));
        DomainConcurrencyProperties bound = new Binder(source)
                .bind("restless.concurrency", DomainConcurrencyProperties.class).get();
        assertThat(bound.limits().get(Domain.AUCTION)).isEqualTo(new Limit(4, 16, Duration.ofMillis(200)));
    }

    @Test
    void enabledWithoutLimitsFailsStartup() {
        assertThatThrownBy(() -> new DomainConcurrencyProperties(true, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
