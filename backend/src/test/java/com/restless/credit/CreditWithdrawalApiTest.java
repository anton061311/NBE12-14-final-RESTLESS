package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

@DisplayName("주최자 모의 출금 API")
class CreditWithdrawalApiTest extends CreditChargeTestSupport {

    String bearerAs(Long userId, String role) {
        return "Bearer " + tokenProvider.issue(userId, role).value();
    }

    MvcResult withdraw(Long userId, String role, String amount, String key) throws Exception {
        var request = post("/api/me/credit-withdrawals")
                .header(HttpHeaders.AUTHORIZATION, bearerAs(userId, role))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + "}");
        if (key != null) request.header("Idempotency-Key", key);
        return mockMvc.perform(request).andReturn();
    }

    long withdrawalCount(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM credit_withdrawals WHERE user_id = ?", Long.class, userId);
    }

    @Test
    void 성공_같은_키_재요청_다른_금액_충돌() throws Exception {
        Long user = f.user("ORGANIZER");
        f.credit(user, 5_000);

        MvcResult first = withdraw(user, "ORGANIZER", "2000", "withdraw-key");
        assertThat(first.getResponse().getStatus()).as(contentOf(first)).isEqualTo(201);
        Long withdrawalId = ((Number) JsonPath.read(contentOf(first), "$.withdrawalId")).longValue();
        assertThat(JsonPath.<Number>read(contentOf(first), "$.amount").longValue()).isEqualTo(2_000);
        assertThat(JsonPath.<Number>read(contentOf(first), "$.availableAmount").longValue()).isEqualTo(3_000);

        MvcResult replay = withdraw(user, "ORGANIZER", "2000", "withdraw-key");
        assertThat(replay.getResponse().getStatus()).as(contentOf(replay)).isEqualTo(200);
        assertThat(JsonPath.<Number>read(contentOf(replay), "$.withdrawalId").longValue()).isEqualTo(withdrawalId);
        assertThat(JsonPath.<Number>read(contentOf(replay), "$.availableAmount").longValue()).isEqualTo(3_000);

        MvcResult conflict = withdraw(user, "ORGANIZER", "3000", "withdraw-key");
        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertThat(codeOf(conflict)).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(balance(user)).isEqualTo(3_000);
        assertThat(withdrawalCount(user)).isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 최소금액_사용가능액_초과와_묶인_크레딧을_검증한다() throws Exception {
        Long exact = f.user("ORGANIZER");
        f.credit(exact, 1_000);
        assertThat(withdraw(exact, "ORGANIZER", "999", "too-small").getResponse().getStatus()).isEqualTo(400);
        MvcResult minimum = withdraw(exact, "ORGANIZER", "1000", "minimum");
        assertThat(minimum.getResponse().getStatus()).as(contentOf(minimum)).isEqualTo(201);
        assertThat(balance(exact)).isZero();

        Long oneOver = f.user("ORGANIZER");
        f.credit(oneOver, 2_500);
        MvcResult over = withdraw(oneOver, "ORGANIZER", "2501", "over-by-one");
        assertThat(over.getResponse().getStatus()).isEqualTo(409);
        assertThat(codeOf(over)).isEqualTo("CREDIT_INSUFFICIENT");
        MvcResult exactAvailable = withdraw(oneOver, "ORGANIZER", "2500", "all-available");
        assertThat(exactAvailable.getResponse().getStatus()).isEqualTo(201);
        assertThat(balance(oneOver)).isZero();

        Long held = f.user("ORGANIZER");
        Long seller = f.user("ORGANIZER");
        f.credit(held, 60_000);
        Long walletId = jdbc.queryForObject("SELECT credit_wallet_id FROM credit_wallets WHERE user_id = ?", Long.class, held);
        Long auction = f.openAuction(seller);
        LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("""
            INSERT INTO auction_bids (auction_id, bidder_user_id, bid_amount, bid_sequence, request_key, accepted_at)
            VALUES (?, ?, 50000, 1, ?, ?)
            """, auction, held, UUID.randomUUID().toString(), now);
        Long bid = jdbc.queryForObject("SELECT MAX(auction_bid_id) FROM auction_bids", Long.class);
        jdbc.update("""
            INSERT INTO credit_holds (credit_wallet_id, auction_bid_id, held_amount, status, held_at)
            VALUES (?, ?, 50000, 'HELD', ?)
            """, walletId, bid, now);
        Long hold = jdbc.queryForObject("SELECT credit_hold_id FROM credit_holds WHERE auction_bid_id = ?", Long.class, bid);
        jdbc.update("UPDATE credit_wallets SET reserved_amount = 50000 WHERE credit_wallet_id = ?", walletId);
        jdbc.update("""
            INSERT INTO credit_transactions (credit_wallet_id, credit_hold_id, transaction_type, balance_delta,
                reserved_delta, balance_after, reserved_after, operation_key, created_at)
            VALUES (?, ?, 'HOLD', 0, 50000, 60000, 50000, ?, ?)
            """, walletId, hold, "HOLD:" + bid, now);
        MvcResult reservedOver = withdraw(held, "ORGANIZER", "10001", "reserved-over");
        assertThat(reservedOver.getResponse().getStatus()).isEqualTo(409);
        assertThat(codeOf(reservedOver)).isEqualTo("CREDIT_INSUFFICIENT");
        MvcResult available = withdraw(held, "ORGANIZER", "10000", "reserved-exact");
        assertThat(available.getResponse().getStatus()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT reserved_amount FROM credit_wallets WHERE credit_wallet_id = ?", Long.class, walletId))
                .isEqualTo(50_000);
        f.assertInvariants();
    }

    @Test
    void 권한_키와_금액_입력값을_검증한다() throws Exception {
        Long user = f.user("USER");
        Long organizer = f.user("ORGANIZER");
        f.credit(organizer, 2_000);
        assertThat(withdraw(user, "USER", "1000", "user-key").getResponse().getStatus()).isEqualTo(403);
        mockMvc.perform(post("/api/me/credit-withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isUnauthorized());
        assertThat(withdraw(organizer, "ORGANIZER", "1000", null).getResponse().getStatus()).isEqualTo(400);
        assertThat(withdraw(organizer, "ORGANIZER", "1000", " ").getResponse().getStatus()).isEqualTo(400);
        assertThat(withdraw(organizer, "ORGANIZER", "1000", "k".repeat(65)).getResponse().getStatus()).isEqualTo(400);
        assertThat(withdraw(organizer, "ORGANIZER", "1000.5", "fraction").getResponse().getStatus()).isEqualTo(400);
        assertThat(withdraw(organizer, "ORGANIZER", "null", "null-amount").getResponse().getStatus()).isEqualTo(400);
        assertThat(withdraw(organizer, "ORGANIZER", "1000", "valid-key").getResponse().getStatus()).isEqualTo(201);
        Long admin = f.user("ADMIN");
        f.credit(admin, 1_000);
        MvcResult adminSuccess = withdraw(admin, "ADMIN", "1000", "admin-withdraw");
        assertThat(adminSuccess.getResponse().getStatus()).isEqualTo(201);
        Long noWallet = f.user("ADMIN");
        MvcResult missingWallet = withdraw(noWallet, "ADMIN", "1000", "no-wallet");
        assertThat(missingWallet.getResponse().getStatus()).isEqualTo(409);
        assertThat(codeOf(missingWallet)).isEqualTo("CREDIT_INSUFFICIENT");
        f.assertInvariants();
    }

    @Test
    void 같은_키_동시_요청은_한_번만_차감한다() throws Exception {
        Long user = f.user("ORGANIZER");
        f.credit(user, 5_000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "3000", "same-key"); });
            var b = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "3000", "same-key"); });
            start.countDown();
            MvcResult first = a.get(15, TimeUnit.SECONDS);
            MvcResult second = b.get(15, TimeUnit.SECONDS);
            assertThat(List.of(first.getResponse().getStatus(), second.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(201, 200);
            assertThat(JsonPath.<Number>read(contentOf(first), "$.withdrawalId"))
                    .isEqualTo(JsonPath.read(contentOf(second), "$.withdrawalId"));
        }
        assertThat(balance(user)).isEqualTo(2_000);
        assertThat(withdrawalCount(user)).isEqualTo(1);
        f.assertInvariants();
    }

    @Test
    void 다른_키_동시_요청은_사용가능_잔액을_넘지_않는다() throws Exception {
        Long user = f.user("ORGANIZER");
        f.credit(user, 5_000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "4000", "key-a"); });
            var b = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "4000", "key-b"); });
            start.countDown();
            MvcResult first = a.get(15, TimeUnit.SECONDS);
            MvcResult second = b.get(15, TimeUnit.SECONDS);
            assertThat(List.of(first.getResponse().getStatus(), second.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThat(balance(user)).isEqualTo(1_000);
        assertThat(withdrawalCount(user)).isEqualTo(1);
        f.assertInvariants();
    }

    @RepeatedTest(20)
    void 출금과_입찰이_경합해도_잔액을_초과하지_않고_완료된다() throws Exception {
        Long user = f.user("ORGANIZER");
        Long seller = f.user("ORGANIZER");
        f.credit(user, 50_000);
        Long auction = f.openAuction(seller);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var withdrawal = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "50000", "withdraw-bid-race"); });
            var bid = pool.submit(() -> {
                start.await();
                return mockMvc.perform(post("/api/auctions/{auctionId}/bids", auction)
                        .header(HttpHeaders.AUTHORIZATION, bearerAs(user, "ORGANIZER"))
                        .header("Idempotency-Key", "bid-withdraw-race")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":50000}"))
                        .andReturn();
            });
            start.countDown();
            MvcResult withdrawResult = withdrawal.get(15, TimeUnit.SECONDS);
            MvcResult bidResult = bid.get(15, TimeUnit.SECONDS);
            assertThat(withdrawResult.getResponse().getStatus()).isIn(201, 409);
            assertThat(bidResult.getResponse().getStatus()).isIn(201, 409);
            assertThat(withdrawResult.getResponse().getStatus() == 201)
                    .isNotEqualTo(bidResult.getResponse().getStatus() == 201);
        }
        f.assertInvariants();
    }

    @RepeatedTest(20)
    void 서로_다른_회원의_동시_출금은_모두_성공한다() throws Exception {
        int members = 4;
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < members; i++) {
            Long user = f.user("ORGANIZER");
            f.credit(user, 5_000);
            users.add(user);
        }
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(members)) {
            var results = users.stream()
                    .map(u -> pool.submit(() -> { start.await(); return withdraw(u, "ORGANIZER", "3000", "each-own-key"); }))
                    .toList();
            start.countDown();
            for (var result : results) {
                MvcResult response = result.get(15, TimeUnit.SECONDS);
                assertThat(response.getResponse().getStatus()).as(contentOf(response)).isEqualTo(201);
            }
        }
        f.assertInvariants();
    }

    @RepeatedTest(20)
    void 잔액을_모두_쓰는_같은_키_동시_요청도_한_번_차감하고_같은_결과를_준다() throws Exception {
        Long user = f.user("ORGANIZER");
        f.credit(user, 3_000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "3000", "drain-key"); });
            var b = pool.submit(() -> { start.await(); return withdraw(user, "ORGANIZER", "3000", "drain-key"); });
            start.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS).getResponse().getStatus(),
                    b.get(15, TimeUnit.SECONDS).getResponse().getStatus())).containsExactlyInAnyOrder(201, 200);
        }
        assertThat(balance(user)).isZero();
        f.assertInvariants();
    }
}
