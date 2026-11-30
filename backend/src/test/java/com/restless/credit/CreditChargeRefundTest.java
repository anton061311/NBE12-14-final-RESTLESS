package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.restless.payment.application.pg.PgCancelCommand;
import com.restless.payment.application.pg.PgCancelResult;
import com.restless.payment.application.pg.PgClient;
import com.restless.auction.application.AuctionCloseService;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

@DisplayName("크레딧 충전 환불")
class CreditChargeRefundTest extends CreditChargeTestSupport {
    @MockitoSpyBean PgClient pg;
    @org.springframework.beans.factory.annotation.Autowired AuctionCloseService closeService;

    @BeforeEach void resetPg() { reset(pg); }

    MvcResult refund(Long userId, Long paymentId, String key) throws Exception {
        return mockMvc.perform(post("/api/payments/{paymentId}/refunds", paymentId)
                .header(HttpHeaders.AUTHORIZATION, bearer(userId)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"사용자 요청\"}"))
                .andReturn();
    }

    long ledgerCount(Long userId, String type) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM credit_transactions t JOIN credit_wallets w
                  ON w.credit_wallet_id = t.credit_wallet_id
                 WHERE w.user_id = ? AND t.transaction_type = ?
                """, Long.class, userId, type);
    }

    void heldCredit(Long bidder, long amount) {
        Long seller = f.user("refund-seller");
        Long auction = f.openAuction(seller);
        heldCreditOn(auction, bidder, amount);
    }

    void heldCreditOn(Long auction, Long bidder, long amount) {
        Long walletId = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id = ?", Long.class, bidder);
        LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO auction_bids (auction_id, bidder_user_id, bid_amount, bid_sequence, request_key, accepted_at)
                VALUES (?, ?, ?, 1, ?, ?)
                """, auction, bidder, amount, UUID.randomUUID().toString(), now);
        Long bidId = jdbc.queryForObject("SELECT MAX(auction_bid_id) FROM auction_bids", Long.class);
        jdbc.update("""
                INSERT INTO credit_holds (credit_wallet_id, auction_bid_id, held_amount, status, held_at)
                VALUES (?, ?, ?, 'HELD', ?)
                """, walletId, bidId, amount, now);
        jdbc.update("UPDATE credit_wallets SET reserved_amount = reserved_amount + ? WHERE credit_wallet_id = ?", amount, walletId);
        Long balance = jdbc.queryForObject("SELECT balance_amount FROM credit_wallets WHERE credit_wallet_id = ?", Long.class, walletId);
        jdbc.update("""
                INSERT INTO credit_transactions (credit_wallet_id, credit_hold_id, transaction_type, balance_delta,
                    reserved_delta, balance_after, reserved_after, operation_key, created_at)
                VALUES (?, (SELECT credit_hold_id FROM credit_holds WHERE auction_bid_id = ?), 'HOLD', 0, ?, ?, ?, ?, ?)
                """, walletId, bidId, amount, balance, amount, "HOLD:" + bidId, now);
    }

    @Test void 환불_성공과_같은_키_재요청은_한_번만_차감한다() throws Exception {
        Long user = f.user("refund-success");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Cancelled("test-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));

        MvcResult result = refund(user, payment, "refund-same-key");
        assertThat(result.getResponse().getStatus()).as(contentOf(result)).isEqualTo(200);
        assertThat(refund(user, payment, "refund-same-key").getResponse().getStatus()).isEqualTo(200);
        assertThat(balance(user)).isZero();
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(paymentStatus(payment)).isEqualTo("CANCELLED");
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        verify(pg, times(1)).cancel(any(PgCancelCommand.class));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_transactions WHERE operation_key = ?",
                Integer.class, "REFUND:" + charge + ":1")).isEqualTo(1);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/me/credit-charges")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].status").value("REFUNDED"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].notRefundableReason").value("ALREADY_REFUNDED"));
        f.assertInvariants();
    }

    @Test void PG_환불_거절은_크레딧을_복구하고_새_시도는_증가한다() throws Exception {
        Long user = f.user("refund-reject");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Rejected("DECLINED", "rejected"),
                new PgCancelResult.Cancelled("test-cancel-retry", Instant.now()))
                .when(pg).cancel(any(PgCancelCommand.class));

        MvcResult rejected = refund(user, payment, "refund-attempt-1");
        assertThat(rejected.getResponse().getStatus()).isEqualTo(409);
        assertThat(codeOf(rejected)).isEqualTo("PAYMENT_REFUND_REJECTED");
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isEqualTo(1);
        MvcResult retry = refund(user, payment, "refund-attempt-2");
        assertThat(retry.getResponse().getStatus()).isEqualTo(200);
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(2);
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(2);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test void PG_응답_불명확이면_차감과_PENDING을_유지하고_재확인_거절은_복구한다() throws Exception {
        Long user = f.user("refund-unknown");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Unknown("timeout", null),
                new PgCancelResult.Rejected("DECLINED", "declined"))
                .when(pg).cancel(any(PgCancelCommand.class));

        MvcResult result = refund(user, payment, UUID.randomUUID().toString());
        assertThat(result.getResponse().getStatus()).isEqualTo(202);
        assertThat(chargeStatus(charge)).isEqualTo("REFUND_PENDING");
        assertThat(paymentStatus(payment)).isEqualTo("CANCEL_UNKNOWN");
        assertThat(balance(user)).isZero();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/me/credit-charges")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].status").value("REFUND_PENDING"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].notRefundableReason").value("REFUND_IN_PROGRESS"));
        ageForReconcile(payment);
        reconciler.runOnce();
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(paymentStatus(payment)).isEqualTo("APPROVED");
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test void 사용_또는_입찰_확보로_사용가능액이_한_크레딧_부족하면_환불을_거절한다() throws Exception {
        Long user = f.user("refund-short");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        heldCredit(user, 1);

        MvcResult result = refund(user, payment, "refund-short-key");

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(JsonPath.<String>read(contentOf(result), "$.details.reason")).isEqualTo("CREDIT_ALREADY_USED");
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(0);
        assertThat(ledgerCount(user, "REFUND")).isZero();
        verify(pg, times(0)).cancel(any(PgCancelCommand.class));
        f.assertInvariants();
    }

    @Test void 사용가능액과_충전액이_정확히_같으면_묶인_금액을_보존하고_환불한다() throws Exception {
        Long user = f.user("refund-exact");
        f.credit(user, 1_000);
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        heldCredit(user, 1_000);
        doReturn(new PgCancelResult.Cancelled("exact-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));

        MvcResult result = refund(user, payment, "refund-exact-key");

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(balance(user)).isEqualTo(1_000);
        assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, user))
                .isEqualTo(1_000);
        f.assertInvariants();
    }

    @Test void 같은_충전의_다른_키_환불_두_건은_하나만_완료된다() throws Exception {
        Long user = f.user("refund-same-race");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Cancelled("race-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { start.await(); return refund(user, payment, "race-key-a"); });
            var second = pool.submit(() -> { start.await(); return refund(user, payment, "race-key-b"); });
            start.countDown();
            MvcResult a = first.get(15, TimeUnit.SECONDS);
            MvcResult b = second.get(15, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.getResponse().getStatus(), b.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(balance(user)).isZero();
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test void 지갑_가용액이_하나의_충전액뿐이면_두_충전의_동시_환불은_하나만_성공한다() throws Exception {
        Long user = f.user("refund-wallet-race");
        Long firstCharge = paidCharge(user, 10_000);
        Long secondCharge = paidCharge(user, 10_000);
        Long firstPayment = paidPaymentId(firstCharge);
        Long secondPayment = paidPaymentId(secondCharge);
        heldCredit(user, 10_000);
        doReturn(new PgCancelResult.Cancelled("wallet-race-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { start.await(); return refund(user, firstPayment, "wallet-race-a"); });
            var second = pool.submit(() -> { start.await(); return refund(user, secondPayment, "wallet-race-b"); });
            start.countDown();
            MvcResult a = first.get(15, TimeUnit.SECONDS);
            MvcResult b = second.get(15, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.getResponse().getStatus(), b.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE user_id = ?", Long.class, user))
                .isEqualTo(10_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_charges WHERE user_id = ? AND status = 'REFUNDED'",
                Integer.class, user)).isEqualTo(1);
        f.assertInvariants();
    }

    @RepeatedTest(20) void 환불과_입찰이_경합해도_둘_중_하나만_가용액을_사용한다() throws Exception {
        Long user = f.user("refund-bid-race");
        Long seller = f.user("refund-bid-seller");
        Long charge = paidCharge(user, 50_000);
        Long payment = paidPaymentId(charge);
        Long auction = f.openAuction(seller);
        doReturn(new PgCancelResult.Cancelled("bid-race-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var refundTask = pool.submit(() -> { start.await(); return refund(user, payment, "refund-bid-key"); });
            var bidTask = pool.submit(() -> {
                start.await();
                return mockMvc.perform(post("/api/auctions/{auctionId}/bids", auction)
                        .header(HttpHeaders.AUTHORIZATION, bearer(user)).header("Idempotency-Key", "refund-bid-race")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":50000}"))
                        .andReturn();
            });
            start.countDown();
            MvcResult refundResult = refundTask.get(15, TimeUnit.SECONDS);
            MvcResult bidResult = bidTask.get(15, TimeUnit.SECONDS);
            assertThat(refundResult.getResponse().getStatus()).isIn(200, 409);
            assertThat(bidResult.getResponse().getStatus()).isIn(200, 201, 409);
            assertThat(refundResult.getResponse().getStatus() == 200)
                    .isNotEqualTo(bidResult.getResponse().getStatus() == 200 || bidResult.getResponse().getStatus() == 201);
        }
        f.assertInvariants();
    }

    @RepeatedTest(20) void 환불과_판매자_낙찰_지급이_경합해도_교착없이_둘다_완료된다() throws Exception {
        Long seller = f.user("refund-close-seller");
        Long winner = f.user("refund-close-winner");
        Long charge = paidCharge(seller, 10_000);
        f.credit(winner, 50_000);
        Long auction = f.openAuction(seller);
        heldCreditOn(auction, winner, 50_000);
        jdbc.update("UPDATE auction_bids SET accepted_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 60 SECOND) WHERE auction_id = ?", auction);
        jdbc.update("UPDATE auctions SET base_ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND), "
                + "ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE auction_id = ?", auction);
        Long payment = paidPaymentId(charge);
        assertThat(paymentStatus(payment)).isEqualTo("APPROVED");
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        doReturn(new PgCancelResult.Cancelled("close-race-cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var refundTask = pool.submit(() -> { start.await(); return refund(seller, payment, "close-race-key"); });
            var closeTask = pool.submit(() -> { start.await(); return closeService.close(auction); });
            start.countDown();
            MvcResult refundResult = refundTask.get(15, TimeUnit.SECONDS);
            assertThat(closeTask.get(15, TimeUnit.SECONDS)).isTrue();
            assertThat(refundResult.getResponse().getStatus()).as(contentOf(refundResult)).isEqualTo(200);
        }
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(balance(seller)).isEqualTo(50_000);
        assertThat(jdbc.queryForObject("SELECT result_type FROM auction_results WHERE auction_id = ?", String.class, auction))
                .isEqualTo("SOLD");
        f.assertInvariants();
    }
}
