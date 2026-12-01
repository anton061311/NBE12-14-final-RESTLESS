package com.restless.auction;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.TestcontainersConfiguration;
import com.restless.auction.application.AuctionCloseService;
import com.restless.auction.application.BidService;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import io.micrometer.core.instrument.MeterRegistry;

/** 시작·종료 서비스를 직접 부른다 (스케줄러는 꺼져 있음). */
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
// MockMvc는 쓰지 않는다. 경매 API 테스트와 같은 Spring 컨텍스트를 다시 쓰려고 설정을 맞춘다.
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuctionCloseServiceTest {
    @Autowired AuctionCloseService closeService;
    @Autowired BidService bidService;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MeterRegistry meters;
    AuctionFixtures f;
    Long seller;
    Long chulsoo;
    Long younghee;

    @BeforeEach void setUp() {
        f = new AuctionFixtures(jdbc);
        f.clean();
        seller = f.user("ORGANIZER");
        chulsoo = f.user("USER");
        younghee = f.user("USER");
        f.credit(chulsoo, 100_000);
        f.credit(younghee, 80_000);
    }

    void bid(Long user, Long auctionId, long amount) {
        bidService.place(user, auctionId, amount, UUID.randomUUID().toString());
    }

    Map<String, Object> result(Long auctionId) {
        return jdbc.queryForMap("SELECT result_type, winning_bid_id, seller_credited_amount FROM auction_results WHERE auction_id = ?", auctionId);
    }

    @Test void 시작_시각이_지난_예정_경매만_연다() {
        Long due = f.auction(seller, Instant.now().minusSeconds(5), Instant.now().plusSeconds(3600));
        Long future = f.auction(seller, Instant.now().plusSeconds(3600), Instant.now().plusSeconds(7200));
        f.setStatus(due, "SCHEDULED");
        f.setStatus(future, "SCHEDULED");

        assertThat(closeService.findDueToOpen(100)).containsExactly(due);
        assertThat(closeService.open(due)).isTrue();
        assertThat(closeService.open(due)).isFalse();
        assertThat(closeService.open(future)).isFalse();
        assertThat(f.status(due)).isEqualTo("OPEN");
        assertThat(f.status(future)).isEqualTo("SCHEDULED");
        assertThat(f.count("SELECT revision FROM auctions WHERE auction_id = ?", due)).isEqualTo(1);
    }

    @Test void 입찰이_있으면_최고_입찰자가_낙찰받고_크레딧이_차감된다() {
        Long auctionId = f.openAuction(seller);
        bid(chulsoo, auctionId, 52_000);
        bid(younghee, auctionId, 61_000);
        f.expireNow(auctionId);

        assertThat(closeService.findDueToClose(100)).containsExactly(auctionId);
        assertThat(closeService.close(auctionId)).isTrue();

        assertThat(f.status(auctionId)).isEqualTo("CLOSED");
        Map<String, Object> r = result(auctionId);
        assertThat(r.get("result_type")).isEqualTo("SOLD");
        Long winning = jdbc.queryForObject(
            "SELECT auction_bid_id FROM auction_bids WHERE auction_id = ? AND bidder_user_id = ?", Long.class, auctionId, younghee);
        assertThat(((Number) r.get("winning_bid_id")).longValue()).isEqualTo(winning);
        assertThat(f.balance(younghee)).isEqualTo(19_000);
        assertThat(f.available(younghee)).isEqualTo(19_000);
        assertThat(f.balance(chulsoo)).isEqualTo(100_000);
        assertThat(f.available(chulsoo)).isEqualTo(100_000);
        assertThat(f.balance(seller)).isEqualTo(61_000);
        assertThat(jdbc.queryForObject("SELECT seller_credited_amount FROM auction_results WHERE auction_id = ?", Long.class, auctionId))
                .isEqualTo(61_000);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE' AND operation_key = ?", "SALE:" + auctionId))
                .isEqualTo(1);
        assertThat(f.count("SELECT COUNT(*) FROM credit_holds WHERE status = 'CAPTURED'")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test void 입찰이_없으면_유찰이다() {
        Long auctionId = f.openAuction(seller);
        f.expireNow(auctionId);
        assertThat(closeService.close(auctionId)).isTrue();
        assertThat(result(auctionId).get("result_type")).isEqualTo("UNSOLD");
        assertThat(result(auctionId).get("winning_bid_id")).isNull();
        assertThat(result(auctionId).get("seller_credited_amount")).isNull();
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE' AND operation_key = ?", "SALE:" + auctionId)).isZero();
        f.assertInvariants();
    }

    @Test void 시작_처리를_놓친_예정_경매도_종료된다() {
        Long auctionId = f.auction(seller, Instant.now().minusSeconds(120), Instant.now().minusSeconds(1));
        f.setStatus(auctionId, "SCHEDULED");
        assertThat(closeService.findDueToOpen(100)).contains(auctionId);
        assertThat(closeService.open(auctionId)).isFalse();
        assertThat(closeService.findDueToClose(100)).contains(auctionId);
        assertThat(closeService.close(auctionId)).isTrue();
        assertThat(f.status(auctionId)).isEqualTo("CLOSED");
        f.assertInvariants();
    }

    @Test void 종료_시각_전이거나_이미_종료됐으면_아무것도_하지_않는다() {
        Long auctionId = f.openAuction(seller);
        bid(chulsoo, auctionId, 50_000);
        assertThat(closeService.close(auctionId)).isFalse();
        assertThat(f.status(auctionId)).isEqualTo("OPEN");

        f.expireNow(auctionId);
        assertThat(closeService.close(auctionId)).isTrue();
        assertThat(closeService.close(auctionId)).isFalse();
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'CAPTURE'")).isEqualTo(1);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE'")).isEqualTo(1);
        assertThat(f.balance(chulsoo)).isEqualTo(50_000);
        f.assertInvariants();
    }

    @Test void 종료된_경매에는_입찰할_수_없다() {
        Long auctionId = f.openAuction(seller);
        f.expireNow(auctionId);
        closeService.close(auctionId);
        f.setEndsAt(auctionId, Instant.now().plusSeconds(3600));     // 시각상 열려 있어도 상태가 CLOSED면 거절
        try {
            bid(chulsoo, auctionId, 50_000);
            throw new AssertionError("bid should be rejected");
        } catch (BusinessException e) {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AUCTION_CLOSED);
        }
    }

    /** 다른 트랜잭션(다른 서버의 스케줄러, 입찰)이 경매 행을 잡고 있는 동안을 만든다. */
    void whileLockedElsewhere(Long auctionId, Runnable action) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        Future<?> holding = holder.submit(() -> tx.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT auction_id FROM auctions WHERE auction_id = ? FOR UPDATE", auctionId);
            locked.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            action.run();
        } finally {
            release.countDown();
            holding.get(30, TimeUnit.SECONDS);
            holder.shutdown();
        }
    }

    double skipped(String action) {
        return meters.counter("auction.scheduler.lock.skipped", "action", action).count();
    }

    @Test void 다른_트랜잭션이_잡은_경매는_기다리지_않고_건너뛰고_다음에_닫는다() throws Exception {
        Long auctionId = f.openAuction(seller);
        bid(chulsoo, auctionId, 50_000);
        f.expireNow(auctionId);
        double before = skipped("close");

        whileLockedElsewhere(auctionId, () -> {
            long started = System.nanoTime();
            assertThat(closeService.close(auctionId)).isFalse();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .as("잠금을 기다리지 않는다 (InnoDB 잠금 대기 기본 50초)").isLessThan(5_000);
        });
        assertThat(f.status(auctionId)).isEqualTo("OPEN");
        assertThat(skipped("close")).isEqualTo(before + 1);

        assertThat(closeService.close(auctionId)).as("다음 주기에는 닫는다").isTrue();
        assertThat(f.status(auctionId)).isEqualTo("CLOSED");
        f.assertInvariants();
    }

    @Test void 다른_트랜잭션이_잡은_예정_경매는_건너뛰고_다음에_연다() throws Exception {
        Long auctionId = f.auction(seller, Instant.now().minusSeconds(5), Instant.now().plusSeconds(3600));
        f.setStatus(auctionId, "SCHEDULED");
        double before = skipped("open");

        whileLockedElsewhere(auctionId, () -> assertThat(closeService.open(auctionId)).isFalse());
        assertThat(f.status(auctionId)).isEqualTo("SCHEDULED");
        assertThat(skipped("open")).isEqualTo(before + 1);

        assertThat(closeService.open(auctionId)).isTrue();
        assertThat(f.status(auctionId)).isEqualTo("OPEN");
    }

    @Test void 없는_경매는_건너뛴_수에_넣지_않는다() {
        double before = skipped("close");
        assertThat(closeService.close(999_999L)).isFalse();
        assertThat(skipped("close")).isEqualTo(before);
    }

    @Test void 종료를_동시에_여러_번_실행해도_결과와_차감은_한_번이다_INV_AU_02() throws Exception {
        Long auctionId = f.openAuction(seller);
        bid(chulsoo, auctionId, 50_000);
        f.expireNow(auctionId);

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return closeService.close(auctionId);
            }));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        int closed = 0;
        for (Future<Boolean> r : results) if (r.get()) closed++;

        assertThat(closed).isEqualTo(1);
        assertThat(f.count("SELECT COUNT(*) FROM auction_results")).isEqualTo(1);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'CAPTURE'")).isEqualTo(1);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE'")).isEqualTo(1);
        assertThat(f.balance(chulsoo)).isEqualTo(50_000);
        f.assertInvariants();
    }

    @Test void 판매자_기존_잔액과_확보액을_유지하며_여러_경매의_낙찰금을_합산한다() throws Exception {
        Long otherSeller = f.user("ORGANIZER");
        f.credit(seller, 100_000);
        Long sellerBidAuction = f.openAuction(otherSeller);
        bid(seller, sellerBidAuction, 50_000);

        Long first = f.openAuction(seller);
        Long second = f.openAuction(seller);
        bid(chulsoo, first, 50_000);
        bid(younghee, second, 60_000);
        f.expireNow(first);
        f.expireNow(second);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> one = pool.submit(() -> { start.await(); return closeService.close(first); });
        Future<Boolean> two = pool.submit(() -> { start.await(); return closeService.close(second); });
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        assertThat(one.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(two.get(1, TimeUnit.SECONDS)).isTrue();

        assertThat(f.balance(seller)).isEqualTo(210_000);
        assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, seller))
                .isEqualTo(50_000);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE' AND credit_wallet_id = (SELECT credit_wallet_id FROM credit_wallets WHERE user_id = ?)", seller))
                .isEqualTo(2);
        f.assertInvariants();
    }

    @Test void 서로의_경매에_낙찰된_두_회원이_동시에_종료해도_지갑_잠금_교착이_없다() throws Exception {
        f.credit(seller, 100_000);
        Long sellersAuction = f.openAuction(seller);
        Long chulsoosAuction = f.openAuction(chulsoo);
        bid(chulsoo, sellersAuction, 50_000);
        bid(seller, chulsoosAuction, 60_000);
        f.expireNow(sellersAuction);
        f.expireNow(chulsoosAuction);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> one = pool.submit(() -> { start.await(); return closeService.close(sellersAuction); });
        Future<Boolean> two = pool.submit(() -> { start.await(); return closeService.close(chulsoosAuction); });
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        assertThat(one.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(two.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(f.balance(seller)).isEqualTo(90_000);
        assertThat(f.balance(chulsoo)).isEqualTo(110_000);
        f.assertInvariants();
    }

    @Test void 낙찰자_지갑을_기다리는_동안_뒤_순서인_판매자_지갑을_먼저_잠그지_않는다() throws Exception {
        Long winner = f.user("USER");
        Long laterSeller = f.user("ORGANIZER");
        f.credit(winner, 100_000);
        f.credit(laterSeller, 1_000);
        Long winnerWallet = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id=?", Long.class, winner);
        Long sellerWallet = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id=?", Long.class, laterSeller);
        assertThat(winnerWallet).isLessThan(sellerWallet);
        Long auction = f.openAuction(laterSeller);
        bidService.place(winner, auction, 50_000, "wallet-order");
        jdbc.update("UPDATE auction_bids SET accepted_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 30 SECOND) WHERE auction_id=?", auction);
        jdbc.update("UPDATE auctions SET base_ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND), "
                + "ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE auction_id=?", auction);
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var closing = tx.execute(status -> {
                jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE credit_wallet_id=? FOR UPDATE", Long.class, winnerWallet);
                var task = pool.submit(() -> closeService.close(auction));
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                assertThat(task.isDone()).isFalse();
                jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE credit_wallet_id=? FOR UPDATE NOWAIT", Long.class, sellerWallet);
                return task;
            });
            assertThat(closing.get(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
        f.assertInvariants();
    }

    @Test void 판매자의_다른_경매_입찰과_종료가_판매자_지갑_ID_순서_양쪽에서_경합해도_완료된다() throws Exception {
        for (boolean sellerWalletFirst : List.of(true, false)) {
            Long targetSeller = f.user("ORGANIZER");
            Long winner = f.user("USER");
            Long externalSeller = f.user("ORGANIZER");
            if (sellerWalletFirst) {
                f.credit(targetSeller, 100_000);
                f.credit(winner, 100_000);
            } else {
                f.credit(winner, 100_000);
                f.credit(targetSeller, 100_000);
            }
            long sellerWalletId = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id = ?", Long.class, targetSeller);
            long winnerWalletId = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id = ?", Long.class, winner);
            assertThat(sellerWalletId < winnerWalletId).isEqualTo(sellerWalletFirst);

            Long target = f.openAuction(targetSeller);
            Long external = f.openAuction(externalSeller);
            bid(winner, external, 50_000);
            bid(winner, target, 50_000);
            f.expireNow(target);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> closing = pool.submit(() -> { start.await(); return closeService.close(target); });
            Future<?> sellerBidding = pool.submit(() -> {
                start.await();
                bid(targetSeller, external, 60_000);
                return null;
            });
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
            assertThat(closing.get(1, TimeUnit.SECONDS)).isTrue();
            sellerBidding.get(1, TimeUnit.SECONDS);
            assertThat(f.balance(targetSeller)).isEqualTo(150_000);
            assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, targetSeller))
                    .isEqualTo(60_000);
            assertThat(f.balance(winner)).isEqualTo(50_000);
            assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, winner))
                    .isZero();
            f.assertInvariants();
        }
    }

    @Test void 낙찰_금액과_확보_금액이_다르면_전체_종료를_롤백한다() {
        Long auctionId = f.openAuction(seller);
        bid(chulsoo, auctionId, 60_000);
        f.expireNow(auctionId);
        jdbc.update("UPDATE credit_holds SET held_amount = 59000 WHERE auction_bid_id = (SELECT auction_bid_id FROM auction_bids WHERE auction_id = ?)", auctionId);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> closeService.close(auctionId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");

        assertThat(f.balance(chulsoo)).isEqualTo(100_000);
        assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, chulsoo))
                .isEqualTo(60_000);
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'CAPTURE'")).isZero();
        assertThat(f.count("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'SALE'")).isZero();
        assertThat(f.count("SELECT COUNT(*) FROM auction_results WHERE auction_id = ?", auctionId)).isZero();
        assertThat(f.status(auctionId)).isEqualTo("OPEN");
    }

    @Test void 종료_직전_입찰과_종료가_경합해도_종료_시각_이후_입찰은_없고_낙찰자는_마지막_입찰자다() throws Exception {
        List<Long> bidders = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Long u = f.user("USER");
            f.credit(u, 1_000_000);
            bidders.add(u);
        }
        // 연장 시간 30초(최소)라 입찰이 오면 종료가 미뤄진다. 종료를 앞당겨 경합을 만든다.
        Long auctionId = f.auction(seller, Instant.now().minusSeconds(60), Instant.now().plusMillis(300));
        jdbc.update("UPDATE auctions SET extension_duration_seconds = 30 WHERE auction_id = ?", auctionId);

        AtomicBoolean stop = new AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(bidders.size() + 1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < bidders.size(); i++) {
            Long user = bidders.get(i);
            long base = 50_000 + i * 1_000L;
            futures.add(pool.submit(() -> {
                long amount = base;
                while (!stop.get()) {
                    try {
                        bidService.place(user, auctionId, amount, UUID.randomUUID().toString());
                    } catch (BusinessException e) {
                        if (e.getErrorCode() == ErrorCode.AUCTION_CLOSED) return;
                    }
                    amount += 10_000;
                }
            }));
        }
        futures.add(pool.submit(() -> {
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline) {
                if (closeService.close(auctionId)) break;
                // 경합 중 종료되게 계속 앞당긴다. 잠금 뒤 재확인이 옛 종료 시각으로 닫는 것을 막는지 본다.
                f.expireNow(auctionId);
            }
            stop.set(true);
            return null;
        }));
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        for (Future<?> fu : futures) fu.get();

        assertThat(f.status(auctionId)).isEqualTo("CLOSED");
        assertThat(f.count("SELECT COUNT(*) FROM auction_results WHERE auction_id = ?", auctionId)).isEqualTo(1);
        f.assertInvariants();
    }
}
