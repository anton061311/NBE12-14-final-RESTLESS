package com.restless.drop.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.TestcontainersConfiguration;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.DropOpenSlots;
import com.restless.drop.application.dto.CreateDropRequest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Concurrent registrations at one opening time across servers: the lock row lets exactly one through (#807). */
@SpringBootTest(properties = {"pg.provider=fake", "spring.docker.compose.enabled=false",
        "restless.drop.queue.scheduler.enabled=false"})
@Import(TestcontainersConfiguration.class)
@DisplayName("드롭 오픈 시각 동시 등록 (#807)")
class DropOpenTimeConcurrencyIntegrationTest {
    private static final int REQUESTS = 8;

    @Autowired DropAdminService admin;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("관리자와 주최자가 같은 오픈 시각으로 동시에 등록하면 한 건만 등록되고 나머지는 400이다")
    void concurrentRegistrationsAtOneOpenTimeCreateOneDrop() throws Exception {
        Instant opens = DropOpenSlots.next();
        Long organizer = organizer();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        List<Future<Long>> results = new ArrayList<>();
        try {
            for (int i = 0; i < REQUESTS; i++) {
                boolean viaOrganizer = i % 2 == 0;
                results.add(pool.submit(() -> {
                    start.await();
                    var request = request(opens);
                    return viaOrganizer ? admin.createAsOrganizer(organizer, request).dropId() : admin.create(request).dropId();
                }));
            }
            start.countDown();
            int created = 0;
            int rejected = 0;
            for (Future<Long> result : results) {
                try {
                    result.get(30, TimeUnit.SECONDS);
                    created++;
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOfSatisfying(BusinessException.class,
                            b -> assertThat(b.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
                    rejected++;
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(rejected).isEqualTo(REQUESTS - 1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM drops WHERE opens_at = ?", Integer.class, Timestamp.from(opens)))
                .isEqualTo(1);
    }

    private static CreateDropRequest request(Instant opens) {
        return new CreateDropRequest("동시 드롭", "설명", "url", opens, opens.plus(Duration.ofHours(1)),
                List.of(new CreateDropRequest.Variant("SKU-" + UUID.randomUUID().toString().substring(0, 8), "M", 1000L, 1)));
    }

    private Long organizer() {
        String email = UUID.randomUUID() + "@drop-open-time.test";
        jdbc.update("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', 'drop-open-time', 'ORGANIZER', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, email);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }
}
