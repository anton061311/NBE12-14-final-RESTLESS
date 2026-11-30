package com.restless.drop.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.restless.TestcontainersConfiguration;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.dto.CreateDropRequest;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.drop.domain.DropQueueStatus;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 대기 수요 진입 마감 (#660). 배수 1.2를 켠 실제 MySQL에서 진입 거절, 기존 대기 유지, 다시 열림과
 * 동시 진입, 동시 입장 작업, TX1이 겹칠 때 INV-01, INV-02, INV-06, INV-16, INV-17을 본다.
 */
@DisplayName("대기 수요 진입 마감 (#660)")
@SpringBootTest(properties = {"pg.provider=fake", "spring.docker.compose.enabled=false",
        "restless.drop.queue.required=true", "restless.drop.queue.scheduler.enabled=false",
        "restless.drop.queue.admit-per-run=3", "restless.drop.queue.entry-demand-ratio=1.2"})
@Import({TestcontainersConfiguration.class, DropEntryDemandIntegrationTest.TimeConfig.class})
class DropEntryDemandIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired DropAdminService admin;
    @Autowired DropQueueService queue;
    @Autowired DropReservationService reservations;
    @Autowired DropQueueAdmissionJob job;
    @Autowired MutableClock clock;
    private final Instant opens = Instant.parse("2026-11-30T03:00:00Z");
    private ExecutorService pool;
    private Long drop;
    private Long variant;

    @BeforeEach
    void seed() {
        clock.now = opens;
        pool = Executors.newFixedThreadPool(8);
    }

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    private void createDrop(int stock) {
        Long owner = newUser();
        var now = Timestamp.from(opens);
        var venueName = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO venues (name, address, timezone, status, created_at) VALUES (?, '서울', 'Asia/Seoul', 'ACTIVE', ?)", venueName, now);
        var venue = jdbc.queryForObject("SELECT id FROM venues WHERE name = ?", Long.class, venueName);
        jdbc.update("INSERT INTO concerts (venue_id, seller_id, title, status, created_at) VALUES (?, ?, ?, 'SCHEDULED', ?)",
                venue, owner, venueName, now);
        var concert = jdbc.queryForObject("SELECT id FROM concerts WHERE title = ?", Long.class, venueName);
        drop = admin.create(new CreateDropRequest(concert, "상품", "설명", "url", opens, opens.plusSeconds(3600),
                List.of(new CreateDropRequest.Variant("SKU", "M", 39000L, stock)))).dropId();
        admin.publish(drop);
        variant = jdbc.queryForObject("SELECT id FROM drop_variants WHERE drop_id = ?", Long.class, drop);
        // Rows of earlier tests share this database. The job must only see this SKU's live rows.
        jdbc.update("UPDATE drop_queue_entries SET status='CLOSED' WHERE status IN ('WAITING','ADMITTED') AND variant_id <> ?", variant);
    }

    private Long newUser() {
        var email = UUID.randomUUID() + "@demand.test";
        var now = Timestamp.from(opens);
        jdbc.update("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', 'demand', 'USER', 'ACTIVE', ?, ?)
                """, email, now, now);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private boolean enter(Long user) {
        try {
            queue.enter(drop, user, variant);
            return true;
        } catch (BusinessException e) {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DROP_SOLD_OUT);
            return false;
        }
    }

    private int rows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM drop_queue_entries WHERE variant_id = ?", Integer.class, variant);
    }

    private Map<String, Object> stock() {
        return jdbc.queryForMap("""
                SELECT SUM(total_quantity) total, SUM(available_quantity) available, SUM(reserved_quantity) reserved,
                       SUM(sold_quantity) sold, MIN(available_quantity) min_available FROM drop_inventory_buckets
                WHERE variant_id = ?""", variant);
    }

    private long count(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM drop_queue_entries WHERE variant_id = ? AND status = ?",
                Long.class, variant, status);
    }

    private long validAdmissions() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM drop_queue_entries WHERE variant_id = ? AND status = 'ADMITTED' AND admitted_until > ?",
                Long.class, variant, Timestamp.from(clock.now));
    }

    private CreateDropReservationRequest request() {
        return new CreateDropReservationRequest(variant, "회원", "010-1234-5678", "서울");
    }

    @Test
    @DisplayName("대기 + 허가가 재고 x 1.2를 넘으면 새 진입은 409이고 행을 만들지 않는다. 기존 대기는 그대로다")
    void entriesStopOnceDemandExceedsStockTimesRatio() {
        createDrop(5); // limit 6: the 7th entry makes 7 > 6
        List<Long> accepted = new ArrayList<>();
        List<Long> rejected = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Long user = newUser();
            (enter(user) ? accepted : rejected).add(user);
        }
        assertThat(accepted).hasSize(7);
        assertThat(rejected).hasSize(3);
        assertThat(rows()).isEqualTo(7);

        // A waiter who sends the entry again is rejected too, but the row and GET /queue/me stay WAITING.
        assertThatThrownBy(() -> queue.enter(drop, accepted.get(0), variant)).isInstanceOfSatisfying(
                BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DROP_SOLD_OUT));
        assertThat(queue.me(drop, accepted.get(0)).orElseThrow().status()).isEqualTo(DropQueueStatus.WAITING);
        assertThat(rows()).isEqualTo(7);

        // INV-06: a rejected entrant has no admission and cannot hold stock.
        assertThatThrownBy(() -> reservations.create(drop, rejected.get(0), "k-" + UUID.randomUUID(), request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DROP_ADMISSION_REQUIRED));

        // INV-16: admission still issues no more than available.
        for (int i = 0; i < 4; i++) job.runOnce();
        assertThat(validAdmissions()).isEqualTo(5);
        assertThat(count("WAITING")).isEqualTo(2);
    }

    @Test
    @DisplayName("허가가 만료되고 대기가 이탈하면 다음 재확인부터 다시 받는다")
    void reopensWhenDemandLapses() {
        createDrop(2); // limit 2.4: the 3rd entry makes 3 > 2.4
        for (int i = 0; i < 3; i++) assertThat(enter(newUser())).isTrue();
        assertThat(enter(newUser())).isFalse();
        job.runOnce();
        assertThat(validAdmissions()).isEqualTo(2);

        // Admissions (5m) lapse and the waiter's heartbeat (40s) is stale. Nothing was held.
        clock.now = opens.plus(Duration.ofMinutes(6));
        assertThat(enter(newUser())).isTrue();
        assertThat(((Number) stock().get("available")).longValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("동시 진입, 동시 입장 작업, 동시 TX1이 겹쳐도 재고는 넘지 않고(INV-01, 02) 허가는 재고 이하(INV-16), 품절 뒤 대기는 남지 않는다(INV-17)")
    void concurrentEntriesJobsAndHoldsKeepInvariants() throws Exception {
        createDrop(10);
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < 40; i++) users.add(newUser());
        var start = new CountDownLatch(1);
        List<Future<Boolean>> entered = new ArrayList<>();
        for (Long user : users) entered.add(pool.submit(() -> { start.await(); return enter(user); }));
        start.countDown();
        List<Long> accepted = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < users.size(); i++) if (entered.get(i).get(30, TimeUnit.SECONDS)) accepted.add(users.get(i));
        assertThat(accepted.size()).as("at least stock x ratio enter").isGreaterThanOrEqualTo(12);
        assertThat(rows()).isEqualTo(accepted.size());

        int created = 0;
        for (int round = 0; round < 20 && (count("WAITING") > 0 || count("ADMITTED") > 0); round++) {
            List<Future<?>> jobs = List.of(pool.submit(job::runOnce), pool.submit(job::runOnce));
            for (var f : jobs) f.get(30, TimeUnit.SECONDS);
            long available = ((Number) stock().get("available")).longValue();
            assertThat(validAdmissions()).as("INV-16 round " + round).isLessThanOrEqualTo(available);
            List<Long> admitted = jdbc.queryForList("SELECT user_id FROM drop_queue_entries WHERE variant_id = ? AND status = 'ADMITTED'",
                    Long.class, variant);
            List<Callable<Boolean>> holds = new ArrayList<>();
            for (Long user : admitted) holds.add(() -> {
                try {
                    reservations.create(drop, user, "k-" + user, request());
                    return true;
                } catch (BusinessException e) {
                    return false;
                }
            });
            for (var f : pool.invokeAll(holds, 30, TimeUnit.SECONDS)) if (f.get()) created++;
        }
        job.runOnce();

        var stock = stock();
        assertThat(created).isEqualTo(10);
        assertThat(((Number) stock.get("available")).longValue()).isZero();
        assertThat(((Number) stock.get("reserved")).longValue()).isEqualTo(10);
        assertThat(((Number) stock.get("total")).longValue()).isEqualTo(10);
        assertThat(((Number) stock.get("min_available")).longValue()).isGreaterThanOrEqualTo(0);
        assertThat(count("CONSUMED")).isEqualTo(10);
        assertThat(count("WAITING")).as("INV-17").isZero();
        assertThat(count("ADMITTED")).as("INV-17").isZero();
        // After sold out the sold-out path rejects; nothing new is created.
        assertThat(enter(newUser())).isFalse();
        assertThat(rows()).isEqualTo(accepted.size());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfig {
        @Bean @Primary
        MutableClock testClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        volatile Instant now = Instant.EPOCH;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
