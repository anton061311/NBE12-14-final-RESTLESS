package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.restless.auction.application.AuctionCloseService;
import com.restless.auction.application.AuctionSettledEvent;
import com.restless.auction.application.BidService;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

@RecordApplicationEvents
class AuctionNotificationEventTest extends NotificationTestSupport {
    @Autowired AuctionCloseService closeService;
    @Autowired BidService bids;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ApplicationEvents applicationEvents;

    @Test
    void 추월_낙찰_입찰_없는_유찰은_결과별_회원에게_알림을_만든다() throws Exception {
        Long seller = user();
        Long firstBidder = user();
        Long winner = user();
        fixtures.credit(firstBidder, 100_000);
        fixtures.credit(winner, 100_000);
        Long auction = fixtures.openAuction(seller);
        String firstKey = UUID.randomUUID().toString();
        assertThat(bid(firstBidder, auction, 50_000, firstKey).getResponse().getStatus()).isEqualTo(201);
        String winnerKey = UUID.randomUUID().toString();
        assertThat(bid(winner, auction, 51_000, winnerKey).getResponse().getStatus()).isEqualTo(201);
        await(() -> notificationCount(firstBidder) == 1);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, firstBidder))
                .isEqualTo("AUCTION_OUTBID");
        assertThat(jdbc.queryForObject("SELECT target_type FROM notifications WHERE user_id=?", String.class, firstBidder))
                .isEqualTo("AUCTION");
        assertThat(jdbc.queryForObject("SELECT target_id FROM notifications WHERE user_id=?", Long.class, firstBidder))
                .isEqualTo(auction);
        bid(winner, auction, 51_000, winnerKey);
        Thread.sleep(100);
        assertThat(notificationCount(firstBidder)).isEqualTo(1);

        expire(auction);
        assertThat(closeService.close(auction)).isTrue();
        await(() -> notificationCount(winner) == 1 && notificationCount(seller) == 1);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, winner))
                .isEqualTo("AUCTION_WON");
        assertThat(jdbc.queryForObject("SELECT event_key FROM notifications WHERE user_id=?", String.class, seller))
                .isEqualTo("SOLD:" + auction);
        assertThat(missing(auction)).isEmpty();
        jdbc.update("DELETE FROM notifications WHERE user_id IN (?, ?)", winner, seller);
        assertThat(missing(auction)).containsExactlyInAnyOrder("AUCTION_WON:" + winner, "AUCTION_SOLD:" + seller);

        Long unsoldSeller = user();
        Long unsold = fixtures.openAuction(unsoldSeller);
        expire(unsold);
        assertThat(closeService.close(unsold)).isTrue();
        await(() -> notificationCount(unsoldSeller) == 1);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, unsoldSeller))
                .isEqualTo("AUCTION_UNSOLD");
        AuctionSettledEvent unsoldEvent = applicationEvents.stream(AuctionSettledEvent.class)
                .filter(event -> event.auctionId().equals(unsold)).findFirst().orElseThrow();
        assertThat(unsoldEvent.winnerUserId()).isNull();
        assertThat(unsoldEvent.amount()).isNull();
    }

    @Test
    void 입찰_트랜잭션이_롤백되면_추월_알림을_발행하지_않는다() throws Exception {
        Long seller = user();
        Long first = user();
        Long second = user();
        fixtures.credit(first, 100_000);
        fixtures.credit(second, 100_000);
        Long auction = fixtures.openAuction(seller);
        bids.place(first, auction, 50_000, "rollback-first");

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            bids.place(second, auction, 51_000, "rollback-second");
            tx.setRollbackOnly();
        });
        // 커밋 전에 발행하면 전용 스레드가 저장할 시간을 준다.
        Thread.sleep(1_500);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auction_bids WHERE auction_id=?", Integer.class, auction))
                .isEqualTo(1);
        assertThat(notificationCount(first)).isZero();
    }

    @RepeatedTest(20)
    void 연결_풀이_작아도_동시_입찰과_알림_저장이_요청을_막지_않는다() throws Exception {
        Long seller = user();
        Long current = user();
        Long bidderA = user();
        Long bidderB = user();
        fixtures.credit(current, 100_000);
        fixtures.credit(bidderA, 100_000);
        fixtures.credit(bidderB, 100_000);
        Long auction = fixtures.openAuction(seller);
        assertThat(bid(current, auction, 50_000, UUID.randomUUID().toString()).getResponse().getStatus()).isEqualTo(201);

        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return bid(bidderA, auction, 51_000, UUID.randomUUID().toString()).getResponse().getStatus(); });
            var second = pool.submit(() -> { start.await(); return bid(bidderB, auction, 52_000, UUID.randomUUID().toString()).getResponse().getStatus(); });
            start.countDown();
            List<Integer> statuses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(statuses).contains(201);
            assertThat(statuses).allMatch(status -> status == 201 || status == 409);
        } finally {
            pool.shutdownNow();
        }
        await(() -> notificationCount(current) + notificationCount(bidderA) + notificationCount(bidderB) >= 1);
    }

    /** 누락 확인 쿼리가 찾은 이 경매의 알림 (종류:받을 회원). */
    private List<String> missing(Long auction) throws Exception {
        String sql;
        try (var in = getClass().getResourceAsStream("/harness/notification-missing-events.sql")) {
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        return jdbc.execute((java.sql.Connection connection) -> {
            List<String> found = new java.util.ArrayList<>();
            try (var statement = connection.createStatement()) {
                statement.execute("SET @notification_enabled_at = UTC_TIMESTAMP(6) - INTERVAL 1 HOUR");
                try (var rs = statement.executeQuery(sql)) {
                    while (rs.next()) {
                        if (rs.getString(1).startsWith("AUCTION_") && rs.getLong(2) == auction) {
                            found.add(rs.getString(1) + ":" + rs.getLong(3));
                        }
                    }
                }
            }
            return found;
        });
    }

    private MvcResult bid(Long user, Long auction, long amount, String key) throws Exception {
        return mockMvc.perform(post("/api/auctions/{id}/bids", auction)
                .header(HttpHeaders.AUTHORIZATION, bearer(user)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}"))
                .andReturn();
    }

    private void expire(Long auctionId) {
        jdbc.update("UPDATE auctions SET base_ends_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 2 SECOND), "
                + "ends_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 2 SECOND) WHERE auction_id=?", auctionId);
    }
}
