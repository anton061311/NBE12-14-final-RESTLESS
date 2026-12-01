package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.notification.application.NotificationQueryService;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

@org.springframework.test.context.TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=20")
class NotificationWriterConcurrencyTest extends NotificationTestSupport {
    @Autowired NotificationWriter writer;
    @Autowired NotificationQueryService queries;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void 추월_알림을_묶고_오래된_사건은_무시하며_읽은_뒤에는_새_알림을_만든다() {
        Long owner = user();
        Instant firstAt = Instant.parse("2026-11-30T00:00:00Z");
        writer.save(outbid(owner, 100L, firstAt, "first"));
        writer.save(outbid(owner, 102L, firstAt.plusSeconds(1), "newer"));
        writer.save(outbid(owner, 101L, firstAt.plusSeconds(0), "stale"));
        assertThat(notificationCount(owner)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT event_key FROM notifications WHERE user_id=?", String.class, owner))
                .isEqualTo("OUTBID:102");
        Long notificationId = jdbc.queryForObject("SELECT notification_id FROM notifications WHERE user_id=?", Long.class, owner);
        queries.read(owner, notificationId);
        writer.save(outbid(owner, 103L, firstAt.plusSeconds(2), "after-read"));
        assertThat(notificationCount(owner)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=? AND read_at IS NULL AND collapse_key IS NOT NULL",
                Integer.class, owner)).isEqualTo(1);
    }

    @RepeatedTest(20)
    void 같은_경매_추월을_동시에_저장해도_교착과_중복이_없고_입찰_ID가_큰_사건이_남는다() throws Exception {
        Long owner = user();
        Instant at = Instant.now();
        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var older = pool.submit(() -> { start.await(); writer.save(outbid(owner, 1L, at, "older")); return null; });
            var newer = pool.submit(() -> { start.await(); writer.save(outbid(owner, 2L, at, "newer")); return null; });
            start.countDown();
            older.get(5, TimeUnit.SECONDS);
            newer.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(notificationCount(owner)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT event_key FROM notifications WHERE user_id=?", String.class, owner))
                .isEqualTo("OUTBID:2");
    }

    @RepeatedTest(20)
    void 읽음_처리와_추월_갱신이_경합해도_최신_추월이_사라지지_않는다() throws Exception {
        Long owner = user();
        Instant at = Instant.now();
        writer.save(outbid(owner, 10L, at, "initial"));
        Long rowId = jdbc.queryForObject("SELECT notification_id FROM notifications WHERE user_id=?", Long.class, owner);
        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var reading = pool.submit(() -> { start.await(); queries.read(owner, rowId); return null; });
            var outbidding = pool.submit(() -> { start.await(); writer.save(outbid(owner, 11L, at.plusMillis(1), "latest")); return null; });
            start.countDown();
            reading.get(5, TimeUnit.SECONDS);
            outbidding.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        List<String> keys = jdbc.query("SELECT event_key FROM notifications WHERE user_id=?", (rs, n) -> rs.getString(1), owner);
        assertThat(keys).contains("OUTBID:11");
    }

    @RepeatedTest(20)
    void 여러_회원의_저장과_읽음이_동시에_와도_교착이_없다() throws Exception {
        Instant at = Instant.now();
        var pool = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var jobs = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int u = 0; u < 8; u++) {
                Long owner = user();
                for (int worker = 0; worker < 2; worker++) {
                    long base = 1_000L * (worker + 1);
                    jobs.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < 15; i++) {
                            if (i % 3 == 2) queries.readAll(owner);
                            else writer.save(outbid(owner, base + i, at.plusMillis(i), "body"));
                            if (i % 4 == 0) writer.save(new NotificationRequest(owner, "AUCTION_WON", "제목", "내용",
                                    "AUCTION", 1L, "WON:" + i, null, at));
                        }
                        return null;
                    }));
                }
            }
            start.countDown();
            for (var job : jobs) job.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 범위 조건 UPDATE는 회원 인덱스와 PK를 합쳐 읽으며(index merge) 범위 끝 다음인 이웃 회원의 행까지 잠갔다 (L-08).
     * 실행 계획에 따라 달라지므로 이웃의 행을 잠가 둔 채 여러 크기로 확인한다.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 5, 8, 13})
    void 모두_읽음은_회원_번호가_다음인_이웃의_잠긴_행을_기다리지_않는다(int unread) throws Exception {
        jdbc.update("DELETE FROM notifications");
        Long owner = user();
        Long neighbor = user();
        Instant at = Instant.now();
        for (int i = 0; i < unread; i++) {
            for (Long user : List.of(neighbor, owner)) {
                writer.save(new NotificationRequest(user, "AUCTION_WON", "제목", "내용", "AUCTION", 1L, "WON:" + i, null, at));
            }
        }
        // 뒤에 다른 회원의 알림이 쌓여 있으면 index merge를 고른다.
        Long later = user();
        for (int i = 0; i < 300; i++) {
            writer.save(new NotificationRequest(later, "AUCTION_WON", "제목", "내용", "AUCTION", 1L, "WON:" + i, null, at));
        }
        jdbc.execute("ANALYZE TABLE notifications");
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        try (var pool = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(status -> {
                // IN으로 한꺼번에 잠그면 작은 테이블에서는 본인 행까지 훑어 잠근다.
                for (Long id : jdbc.queryForList("SELECT notification_id FROM notifications WHERE user_id=?", Long.class, neighbor)) {
                    jdbc.queryForObject("SELECT notification_id FROM notifications WHERE notification_id=? FOR UPDATE", Long.class, id);
                }
                var reading = pool.submit(() -> queries.readAll(owner));
                org.assertj.core.api.Assertions.assertThatCode(() -> reading.get(5, TimeUnit.SECONDS))
                        .doesNotThrowAnyException();
            });
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=? AND read_at IS NULL",
                Integer.class, owner)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=? AND read_at IS NULL",
                Integer.class, neighbor)).isEqualTo(unread);
    }

    @Test
    void 모두_읽음이_행을_기다리는_동안_이웃_회원의_저장을_막지_않는다() throws Exception {
        Long neighbor = user();
        Long owner = user();
        Instant at = Instant.now();
        for (int i = 0; i < 2; i++) {
            writer.save(new NotificationRequest(owner, "AUCTION_WON", "제목", "내용", "AUCTION", 1L, "WON:" + i, null, at));
        }
        Long lastId = jdbc.queryForObject("SELECT MAX(notification_id) FROM notifications WHERE user_id=?", Long.class, owner);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        var pool = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var background = Executors.newSingleThreadExecutor()) {
            var blocker = pool.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT notification_id FROM notifications WHERE notification_id=? FOR UPDATE", Long.class, lastId);
                held.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            held.await();
            var reading = pool.submit(() -> queries.readAll(owner));
            Thread.sleep(1_000);
            assertThat(reading.isDone()).isFalse();
            try {
                background.submit(() -> writer.save(outbid(neighbor, 1L, at, "neighbor"))).get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            blocker.get(10, TimeUnit.SECONDS);
            reading.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void 사건_시각은_UTC로_저장되고_그대로_조회된다() {
        Long owner = user();
        Instant at = Instant.parse("2026-11-30T10:00:00Z");
        writer.save(outbid(owner, 1L, at, "utc"));
        assertThat(jdbc.queryForObject("SELECT DATE_FORMAT(occurred_at, '%Y-%m-%dT%H:%i:%sZ') FROM notifications WHERE user_id=?",
                String.class, owner)).isEqualTo(at.toString());
        assertThat(queries.page(owner, 0, 20).items().getFirst().occurredAt()).isEqualTo(at);
    }

    @Test
    void 중복과_지난_사건은_저장_메트릭을_올리지_않는다() {
        Long owner = user();
        Instant at = Instant.now();
        double before = meters.counter("notification.saved", "type", "AUCTION_OUTBID").count();
        writer.save(outbid(owner, 2L, at, "first"));
        writer.save(outbid(owner, 2L, at, "duplicate"));
        writer.save(outbid(owner, 1L, at, "stale"));
        assertThat(meters.counter("notification.saved", "type", "AUCTION_OUTBID").count() - before).isEqualTo(1);
    }

    private NotificationRequest outbid(Long owner, Long bidId, Instant at, String body) {
        return new NotificationRequest(owner, "AUCTION_OUTBID", "더 높은 입찰이 나왔어요", body,
                "AUCTION", 15L, "OUTBID:" + bidId, "OUTBID:15", at);
    }
}
