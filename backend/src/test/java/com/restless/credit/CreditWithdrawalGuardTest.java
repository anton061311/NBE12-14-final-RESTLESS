package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.restless.auction.application.AuctionCloseService;
import com.restless.credit.application.CreditWalletService;
import com.restless.credit.application.CreditWithdrawalGuard;
import com.restless.payment.application.payable.RefundContext;
import com.restless.payment.domain.PaymentRefundKind;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MvcResult;

class CreditWithdrawalGuardTest extends CreditChargeTestSupport {
    private static final String PASSWORD = "withdraw-pass";
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired CreditWalletService wallets;
    @Autowired AuctionCloseService closeService;
    @Autowired CreditWithdrawalGuard guard;

    Long member() {
        Long id = f.user("USER");
        jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", passwordEncoder.encode(PASSWORD), id);
        return id;
    }

    MvcResult withdraw(Long user) throws Exception {
        return mockMvc.perform(post("/api/me/withdraw")
                .header(HttpHeaders.AUTHORIZATION, bearer(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"" + PASSWORD + "\",\"paidOrderNoticeAgreed\":true}"))
                .andReturn();
    }

    MvcResult bid(Long user, Long auction, long amount) throws Exception {
        return mockMvc.perform(post("/api/auctions/{id}/bids", auction)
                .header(HttpHeaders.AUTHORIZATION, bearer(user))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + "}"))
                .andReturn();
    }

    @Test
    void 최고_입찰자는_막히고_추월되면_탈퇴한다() throws Exception {
        Long seller = member();
        Long bidder = member();
        Long nextBidder = member();
        f.credit(bidder, 100_000);
        f.credit(nextBidder, 100_000);
        Long auction = f.openAuction(seller);
        assertThat(bid(bidder, auction, 50_000).getResponse().getStatus()).isEqualTo(201);
        assertThat(withdraw(bidder).getResponse().getStatus()).isEqualTo(409);
        assertThat(bid(nextBidder, auction, 51_000).getResponse().getStatus()).isEqualTo(201);
        assertThat(withdraw(bidder).getResponse().getStatus()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT balance_amount FROM credit_wallets WHERE user_id = ?", Long.class, bidder))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_transactions t JOIN credit_wallets w "
                + "ON w.credit_wallet_id=t.credit_wallet_id WHERE w.user_id=? AND t.transaction_type='FORFEIT'", Integer.class, bidder))
                .isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 예정_진행_중_경매의_판매자는_막히고_종료되면_탈퇴한다() throws Exception {
        Long seller = member();
        Long auction = f.openAuction(seller);
        jdbc.update("UPDATE auctions SET status='SCHEDULED' WHERE auction_id=?", auction);
        assertThat(withdraw(seller).getResponse().getStatus()).isEqualTo(409);
        jdbc.update("UPDATE auctions SET status='OPEN' WHERE auction_id=?", auction);
        assertThat(withdraw(seller).getResponse().getStatus()).isEqualTo(409);
        jdbc.update("UPDATE auctions SET starts_at=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 1 MINUTE), "
                + "base_ends_at=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 1 SECOND), ends_at=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 1 SECOND) "
                + "WHERE auction_id=?", auction);
        assertThat(closeService.close(auction)).isTrue();
        assertThat(withdraw(seller).getResponse().getStatus()).isEqualTo(204);
        f.assertInvariants();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROCESSING", "UNKNOWN", "CANCEL_PENDING", "CANCEL_UNKNOWN"})
    void 처리_중인_충전_결제는_탈퇴를_막는다(String paymentStatus) throws Exception {
        Long user = member();
        Long charge = newCharge(user, 10_000);
        Prepared prepared = prepare(user, charge, UUID.randomUUID().toString());
        assertThat(prepared.status()).isEqualTo(201);
        jdbc.update("UPDATE payments SET status=?, payment_key=?, approval_started_at=UTC_TIMESTAMP(6), "
                + "approved_at=CASE WHEN ? IN ('CANCEL_PENDING','CANCEL_UNKNOWN') THEN UTC_TIMESTAMP(6) ELSE approved_at END WHERE id=?",
                paymentStatus, UUID.randomUUID().toString(), paymentStatus, prepared.paymentId());
        assertThat(withdraw(user).getResponse().getStatus()).isEqualTo(409);
        f.assertInvariants();
    }

    @Test
    void REFUND_PENDING은_차단하고_결제를_시작하지_않은_충전은_막지_않는다() throws Exception {
        Long user = member();
        Long paid = paidCharge(user, 10_000);
        inTx(() -> handler().onRefundRequesting(paid,
                new RefundContext(paidPaymentId(paid), PaymentRefundKind.CUSTOMER_REFUND)));
        assertThat(withdraw(user).getResponse().getStatus()).isEqualTo(409);
        f.assertInvariants();

        Long readyUser = member();
        Long readyCharge = newCharge(readyUser, 10_000);
        assertThat(prepare(readyUser, readyCharge, UUID.randomUUID().toString()).status()).isEqualTo(201);
        assertThat(withdraw(readyUser).getResponse().getStatus()).isEqualTo(204);
        f.assertInvariants();
    }

    @Test
    void 성공하면_남은_크레딧을_소멸하고_빈_지갑과_지갑_없음은_원장을_남기지_않는다() throws Exception {
        Long user = member();
        f.credit(user, 12_345);
        assertThat(withdraw(user).getResponse().getStatus()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT balance_amount FROM credit_wallets WHERE user_id=?", Long.class, user)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_transactions t JOIN credit_wallets w "
                + "ON w.credit_wallet_id=t.credit_wallet_id WHERE w.user_id=? AND t.transaction_type='FORFEIT'", Integer.class, user))
                .isEqualTo(1);

        Long empty = member();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO credit_wallets(user_id,balance_amount,reserved_amount,created_at,updated_at) VALUES(?,0,0,?,?)",
                empty, now, now);
        assertThat(withdraw(empty).getResponse().getStatus()).isEqualTo(204);
        Long noWallet = member();
        assertThat(withdraw(noWallet).getResponse().getStatus()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type='FORFEIT'", Integer.class))
                .isEqualTo(1);
        assertThatThrownBy(() -> wallets.forfeitOnWithdrawal(noWallet, java.time.Instant.now()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        f.assertInvariants();
    }

    @Test
    void Guard가_지갑을_잠근_동안_다른_트랜잭션은_그_지갑을_잠글_수_없다() throws Exception {
        Long user = member();
        f.credit(user, 10_000);
        Long walletId = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id=?", Long.class, user);
        try (var pool = Executors.newSingleThreadExecutor()) {
            inTx(() -> {
                assertThat(guard.hasActiveParticipation(user)).isFalse();
                var other = pool.submit(() -> inTx(() -> jdbc.queryForObject(
                        "SELECT credit_wallet_id FROM credit_wallets WHERE credit_wallet_id=? FOR UPDATE NOWAIT", Long.class, walletId)));
                assertThatThrownBy(() -> other.get(10, TimeUnit.SECONDS)).hasMessageContaining("NOWAIT");
            });
        }
    }

    @org.junit.jupiter.api.RepeatedTest(20)
    void 탈퇴와_입찰이_경합해도_동시에_성공하지_않고_교착되지_않는다() throws Exception {
        Long bidder = member();
        Long seller = member();
        f.credit(bidder, 100_000);
        Long auction = f.openAuction(seller);
        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var withdrawing = pool.submit(() -> { start.await(); return withdraw(bidder).getResponse().getStatus(); });
            var bidding = pool.submit(() -> { start.await(); return bid(bidder, auction, 50_000).getResponse().getStatus(); });
            start.countDown();
            int withdrawalStatus = withdrawing.get(10, TimeUnit.SECONDS);
            int bidStatus = bidding.get(10, TimeUnit.SECONDS);
            assertThat(withdrawalStatus == 204 && bidStatus == 201).isFalse();
            assertThat(withdrawalStatus).isIn(204, 409);
            assertThat(bidStatus).isIn(201, 404, 409);
        } finally {
            pool.shutdownNow();
        }
        f.assertInvariants();
    }
}
