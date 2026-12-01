package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.restless.auction.application.AuctionCloseService;
import com.restless.credit.domain.CreditTransaction;
import com.restless.credit.domain.CreditTransactionType;
import com.restless.credit.infrastructure.CreditChargeRepository;
import com.restless.credit.infrastructure.CreditTransactionRepository;
import com.restless.payment.application.pg.PgCancelCommand;
import com.restless.payment.application.pg.PgCancelResult;
import com.restless.payment.application.pg.PgClient;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

/** 환불 중간의 DB 오류 복구와, 입찰·낙찰 대금이 섞인 환불 (policy.md 7.2절, TX-AU-7). */
@DisplayName("크레딧 충전 환불 복구")
class CreditRefundRecoveryTest extends CreditChargeTestSupport {
    @MockitoSpyBean PgClient pg;
    @MockitoSpyBean CreditChargeRepository charges;
    @MockitoSpyBean CreditTransactionRepository transactions;
    @Autowired AuctionCloseService closeService;

    @AfterEach
    void resetSpies() {
        reset(pg, charges, transactions);
    }

    @Test
    void PG_응답을_기다리는_동안의_입찰은_이미_차감된_크레딧을_쓰지_못한다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 50_000);
        Long auction = f.openAuction(f.user("USER"));
        AtomicInteger bidStatus = new AtomicInteger();
        doAnswer(call -> {
            try (var pool = Executors.newSingleThreadExecutor()) {
                bidStatus.set(pool.submit(() -> bid(user, auction, 50_000).getResponse().getStatus())
                        .get(10, TimeUnit.SECONDS));
            }
            return new PgCancelResult.Cancelled("cancel", Instant.now());
        }).when(pg).cancel(any(PgCancelCommand.class));

        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(200);

        assertThat(bidStatus.get()).isEqualTo(409);
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(balance(user)).isZero();
        f.assertInvariants();
    }

    @Test
    void PG_취소_뒤_완료_반영이_실패하면_차감을_유지하고_재확인_작업이_완료한다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doAnswer(call -> {
            doThrow(new DataAccessResourceFailureException("injected")).when(charges).findByIdForUpdate(charge);
            return new PgCancelResult.Cancelled("cancel", Instant.now());
        }).when(pg).cancel(any(PgCancelCommand.class));

        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(202);
        assertThat(chargeStatus(charge)).isEqualTo("REFUND_PENDING");
        assertThat(balance(user)).isZero();
        assertThat(paymentStatus(payment)).isNotEqualTo("APPROVED");

        reset(charges);
        doReturn(new PgCancelResult.Cancelled("cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        ageForReconcile(payment);
        reconciler.runOnce();

        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(paymentStatus(payment)).isEqualTo("CANCELLED");
        assertThat(balance(user)).isZero();
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isZero();
        f.assertInvariants();
    }

    @Test
    void 거절_반영에서_복구_내역_저장이_실패하면_함께_롤백되고_재확인_작업이_한_번만_복구한다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Rejected("DECLINED", "rejected")).when(pg).cancel(any(PgCancelCommand.class));
        failLedger(CreditTransactionType.REFUND_REVERT);

        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(202);
        assertThat(chargeStatus(charge)).isEqualTo("REFUND_PENDING");
        assertThat(balance(user)).isZero();
        assertThat(ledgerCount(user, "REFUND_REVERT")).isZero();
        f.assertInvariants();

        reset(transactions);
        ageForReconcile(payment);
        reconciler.runOnce();

        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(paymentStatus(payment)).isEqualTo("APPROVED");
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 결과를_모르던_환불을_재확인_작업이_완료로_확정한다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        doReturn(new PgCancelResult.Unknown("timeout", null), new PgCancelResult.Cancelled("cancel", Instant.now()))
                .when(pg).cancel(any(PgCancelCommand.class));
        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(202);

        ageForReconcile(payment);
        reconciler.runOnce();

        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(paymentStatus(payment)).isEqualTo("CANCELLED");
        assertThat(balance(user)).isZero();
        assertThat(ledgerCount(user, "REFUND")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 차감_내역_저장이_실패하면_환불이_시작되지_않고_PG도_부르지_않는다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        failLedger(CreditTransactionType.REFUND);

        assertThat(refund(user, charge).getResponse().getStatus()).isGreaterThanOrEqualTo(500);

        verify(pg, never()).cancel(any(PgCancelCommand.class));
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(paymentStatus(payment)).isEqualTo("APPROVED");
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(chargeRow(charge).get("refund_attempt")).isEqualTo(0);
        f.assertInvariants();
    }

    @Test
    void 다른_회원의_충전은_환불할_수_없다() throws Exception {
        Long owner = f.user("USER");
        Long charge = paidCharge(owner, 10_000);

        MvcResult result = refundAs(f.user("USER"), paidPaymentId(charge));

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        verify(pg, never()).cancel(any(PgCancelCommand.class));
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(balance(owner)).isEqualTo(10_000);
    }

    @RepeatedTest(20)
    void 거절_복구와_입찰이_경합해도_복구된_크레딧만_쓴다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 50_000);
        Long auction = f.openAuction(f.user("USER"));
        CountDownLatch start = new CountDownLatch(1);
        doAnswer(call -> {
            start.countDown();
            return new PgCancelResult.Rejected("DECLINED", "rejected");
        }).when(pg).cancel(any(PgCancelCommand.class));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var bidding = pool.submit(() -> {
                start.await();
                return bid(user, auction, 50_000);
            });
            assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(409);
            assertThat(bidding.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isIn(201, 409);
        }
        assertThat(chargeStatus(charge)).isEqualTo("PAID");
        assertThat(balance(user)).isEqualTo(50_000);
        assertThat(ledgerCount(user, "REFUND_REVERT")).isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 입찰에_묶인_동안은_환불할_수_없고_추월되면_환불된다() throws Exception {
        Long user = f.user("USER");
        Long rival = f.user("USER");
        f.credit(rival, 100_000);
        Long charge = paidCharge(user, 50_000);
        Long auction = f.openAuction(f.user("USER"));
        doReturn(new PgCancelResult.Cancelled("cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        assertThat(bid(user, auction, 50_000).getResponse().getStatus()).isEqualTo(201);

        assertRejectedAsUsed(refund(user, charge));

        assertThat(bid(rival, auction, 51_000).getResponse().getStatus()).isEqualTo(201);
        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(200);
        assertThat(balance(user)).isZero();
        f.assertInvariants();
    }

    @Test
    void 낙찰에_쓴_충전도_판매_대금으로_사용_가능액이_차면_환불된다() throws Exception {
        Long user = f.user("USER");
        Long buyer = f.user("USER");
        f.credit(buyer, 100_000);
        Long charge = paidCharge(user, 50_000);
        doReturn(new PgCancelResult.Cancelled("cancel", Instant.now())).when(pg).cancel(any(PgCancelCommand.class));
        win(f.openAuction(f.user("USER")), user);
        assertThat(balance(user)).isZero();
        assertRejectedAsUsed(refund(user, charge));

        win(f.openAuction(user), buyer);
        assertThat(balance(user)).isEqualTo(50_000);

        assertThat(refund(user, charge).getResponse().getStatus()).isEqualTo(200);
        assertThat(balance(user)).isZero();
        assertThat(ledgerCount(user, "SALE")).isEqualTo(1);
        f.assertInvariants();
    }

    private void win(Long auction, Long bidder) throws Exception {
        assertThat(bid(bidder, auction, 50_000).getResponse().getStatus()).isEqualTo(201);
        jdbc.update("UPDATE auction_bids SET accepted_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 30 SECOND) WHERE auction_id = ?", auction);
        jdbc.update("UPDATE auctions SET base_ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND), "
                + "ends_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE auction_id = ?", auction);
        assertThat(closeService.close(auction)).isTrue();
    }

    private static void assertRejectedAsUsed(MvcResult result) {
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(JsonPath.<String>read(contentOf(result), "$.details.reason")).isEqualTo("CREDIT_ALREADY_USED");
    }

    private void failLedger(CreditTransactionType type) {
        var error = new DataAccessResourceFailureException("injected: credit_transactions insert failed");
        doThrow(error).when(transactions).save(argThat((CreditTransaction t) -> t != null && t.getTransactionType() == type));
        doThrow(error).when(transactions).saveAndFlush(argThat((CreditTransaction t) -> t != null && t.getTransactionType() == type));
    }

    private MvcResult refund(Long userId, Long charge) throws Exception {
        return refundAs(userId, paidPaymentId(charge));
    }

    private MvcResult refundAs(Long userId, Long payment) throws Exception {
        return mockMvc.perform(post("/api/payments/{paymentId}/refunds", payment)
                .header(HttpHeaders.AUTHORIZATION, bearer(userId)).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"사용자 요청\"}")).andReturn();
    }

    private MvcResult bid(Long userId, Long auction, long amount) throws Exception {
        return mockMvc.perform(post("/api/auctions/{auctionId}/bids", auction)
                .header(HttpHeaders.AUTHORIZATION, bearer(userId)).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}")).andReturn();
    }

    private long ledgerCount(Long userId, String type) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM credit_transactions t JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
                 WHERE w.user_id = ? AND t.transaction_type = ?
                """, Long.class, userId, type);
    }
}
