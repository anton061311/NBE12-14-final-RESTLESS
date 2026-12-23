package com.restless.drop.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.restless.TestcontainersConfiguration;
import com.restless.auth.infrastructure.JwtTokenProvider;
import com.restless.drop.DropOpenSlots;
import com.restless.drop.infrastructure.DropAgentDelegationRepository;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/** 에이전트는 회원이 맡긴 옵션, 가격, 횟수 안에서만 점유하고, 회원이 거두면 바로 멈춘다. */
@SpringBootTest(properties = {"pg.provider=fake", "spring.docker.compose.enabled=false",
        "restless.drop.queue.required=false"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@DisplayName("드롭 에이전트 위임")
class DropAgentDelegationIntegrationTest {

    private static final long PRICE = 159_000;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtTokenProvider tokens;
    @Autowired DropAgentDelegationRepository delegations;
    @Autowired TransactionTemplate tx;

    private Long user;
    private Long dropId;
    private Long size230;
    private Long size240;

    record Response(int status, String body) {
        String code() { return JsonPath.read(body, "$.code"); }
        Long id(String path) { return ((Number) JsonPath.read(body, path)).longValue(); }
    }

    record Grant(Long id, String token) { }

    @BeforeEach
    void seed() throws Exception {
        user = member("USER");
        dropId = onSaleDrop();
        List<Long> variants = jdbc.queryForList("SELECT id FROM drop_variants WHERE drop_id = ? ORDER BY id", Long.class, dropId);
        size230 = variants.get(0);
        size240 = variants.get(1);
    }

    @Test
    @DisplayName("맡긴 옵션을 점유하면 회원의 주문이 생기고, 배송지는 위임에 적은 값이다")
    void holdsForMemberWithDelegatedAddress() throws Exception {
        Grant grant = grant(size230, PRICE);

        Response held = hold(grant, "key-1");

        assertThat(held.status()).as(held.body()).isEqualTo(201);
        var reservation = jdbc.queryForMap("SELECT user_id, variant_id FROM drop_reservations WHERE id = ?",
                held.id("$.reservationId"));
        assertThat(reservation).containsEntry("user_id", user).containsEntry("variant_id", size230);
        assertThat(jdbc.queryForObject("SELECT address FROM order_shipping_snapshots WHERE order_id = ?", String.class,
                held.id("$.orderId"))).isEqualTo("서울시 강남구 1");
        assertThat(usedHolds(grant)).isEqualTo(1);
    }

    @Test
    @DisplayName("세 번까지 점유하고 네 번째는 거절한다")
    void stopsAfterThreeHolds() throws Exception {
        Grant grant = grant(size230, PRICE);
        for (int i = 1; i <= 3; i++) {
            Response held = hold(grant, "key-" + i);
            assertThat(held.status()).as(held.body()).isEqualTo(201);
            releaseByMember(held.id("$.reservationId"));
        }

        Response fourth = hold(grant, "key-4");

        assertThat(fourth.status()).isEqualTo(409);
        assertThat(fourth.code()).isEqualTo("AGENT_DELEGATION_LIMIT_REACHED");
        assertThat(reservationCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("같은 키로 다시 보내면 같은 점유를 돌려주고 횟수를 더 쓰지 않는다")
    void replayDoesNotUseUpDelegation() throws Exception {
        Grant grant = grant(size230, PRICE);
        Response first = hold(grant, "same-key");

        Response again = hold(grant, "same-key");

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.id("$.reservationId")).isEqualTo(first.id("$.reservationId"));
        assertThat(usedHolds(grant)).isEqualTo(1);
    }

    @Test
    @DisplayName("품절로 실패한 점유는 횟수를 쓰지 않는다")
    void soldOutDoesNotUseUpDelegation() throws Exception {
        Grant grant = grant(size230, PRICE);
        jdbc.update("UPDATE drop_inventory_buckets SET sold_quantity = sold_quantity + available_quantity,"
                + " available_quantity = 0 WHERE variant_id = ?", size230);

        assertThat(hold(grant, "key-1").code()).isEqualTo("DROP_SOLD_OUT");

        assertThat(usedHolds(grant)).isZero();
    }

    @Test
    @DisplayName("맡긴 가격보다 비싸거나 맡기지 않은 드롭이면 점유하지 못한다")
    void rejectsOutOfScope() throws Exception {
        assertThat(hold(grant(size230, PRICE - 1), "key-1").code()).isEqualTo("AGENT_DELEGATION_OUT_OF_SCOPE");

        Long otherDrop = onSaleDrop();
        Response other = send(as(grant(size230, PRICE).token(), post("/api/drops/" + otherDrop + "/reservations/agent"))
                .header("Idempotency-Key", "key-2"));

        assertThat(other.status()).as(other.body()).isEqualTo(403);
        assertThat(other.code()).isEqualTo("AGENT_DELEGATION_OUT_OF_SCOPE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM drop_reservations WHERE user_id = ?", Integer.class, user)).isZero();
    }

    @Test
    @DisplayName("맡기지 않은 옵션의 대기열에는 들어가지 못한다")
    void rejectsQueueOfOtherVariant() throws Exception {
        Grant grant = grant(size230, PRICE);

        assertThat(enterQueue(grant, size240).code()).isEqualTo("AGENT_DELEGATION_OUT_OF_SCOPE");
        assertThat(enterQueue(grant, size230).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("횟수를 다 썼거나 가격이 맡긴 값을 넘으면 대기열에 들어가 입장 허가를 쓰지 못한다")
    void rejectsQueueWhenHoldCannotSucceed() throws Exception {
        Grant usedUp = grant(size230, PRICE);
        jdbc.update("UPDATE drop_agent_delegations SET used_holds = max_holds WHERE id = ?", usedUp.id());

        Response limit = enterQueue(usedUp, size230);
        Response price = enterQueue(grant(size230, PRICE - 1), size230);

        assertThat(limit.status()).as(limit.body()).isEqualTo(409);
        assertThat(limit.code()).isEqualTo("AGENT_DELEGATION_LIMIT_REACHED");
        assertThat(price.code()).isEqualTo("AGENT_DELEGATION_OUT_OF_SCOPE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM drop_queue_entries WHERE drop_id = ?", Integer.class, dropId))
                .isZero();
    }

    @Test
    @DisplayName("회원이 거두면 만료 전 토큰도 바로 막힌다")
    void revokedDelegationStopsAtOnce() throws Exception {
        Grant grant = grant(size230, PRICE);
        assertThat(send(as(memberToken(user), delete("/api/me/drop-delegations/" + grant.id()))).status()).isEqualTo(204);

        assertThat(hold(grant, "key-1").code()).isEqualTo("AGENT_DELEGATION_INACTIVE");
        assertThat(enterQueue(grant, size230).code()).isEqualTo("AGENT_DELEGATION_INACTIVE");
        assertThat(send(as(grant.token(), get("/api/drops/" + dropId + "/queue/me"))).code())
                .isEqualTo("AGENT_DELEGATION_INACTIVE");
    }

    @Test
    @DisplayName("남의 위임은 거두지 못한다")
    void cannotRevokeOthersDelegation() throws Exception {
        Grant grant = grant(size230, PRICE);

        assertThat(send(as(memberToken(member("USER")), delete("/api/me/drop-delegations/" + grant.id()))).status()).isEqualTo(404);

        assertThat(hold(grant, "key-1").status()).isEqualTo(201);
    }

    @Test
    @DisplayName("횟수 차감을 동시에 20번 불러도 세 번만 성공한다")
    void concurrentConsumeNeverExceedsLimit() throws Exception {
        Grant grant = grant(size230, PRICE);
        CountDownLatch start = new CountDownLatch(1);
        int consumed = 0;
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<Future<Integer>> results = new ArrayList<>();
            Callable<Integer> consume = () -> {
                start.await();
                return tx.execute(s -> delegations.consumeHold(grant.id(), user, dropId, size230, PRICE, Instant.now()));
            };
            for (int i = 0; i < 20; i++) results.add(pool.submit(consume));
            start.countDown();
            for (var result : results) consumed += result.get();
        }

        assertThat(consumed).isEqualTo(3);
        assertThat(usedHolds(grant)).isEqualTo(3);
    }

    private Grant grant(Long variantId, long maxPrice) throws Exception {
        Response r = send(as(memberToken(user), post("/api/me/drop-delegations")).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"dropId":%d,"variantId":%d,"agentName":"피클","maxPriceAmount":%d,
                         "recipient":"홍길동","phone":"010-1234-5678","address":"서울시 강남구 1"}"""
                        .formatted(dropId, variantId, maxPrice)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return new Grant(r.id("$.delegation.delegationId"), JsonPath.read(r.body(), "$.accessToken"));
    }

    private Response hold(Grant grant, String key) throws Exception {
        return send(as(grant.token(), post("/api/drops/" + dropId + "/reservations/agent")).header("Idempotency-Key", key));
    }

    private Response enterQueue(Grant grant, Long variantId) throws Exception {
        return send(as(grant.token(), post("/api/drops/" + dropId + "/queue/entries"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"variantId\":" + variantId + "}"));
    }

    private void releaseByMember(Long reservationId) throws Exception {
        assertThat(send(as(memberToken(user), post("/api/drops/" + dropId + "/reservations/" + reservationId + "/cancel")))
                .status()).isEqualTo(200);
    }

    private int usedHolds(Grant grant) {
        return jdbc.queryForObject("SELECT used_holds FROM drop_agent_delegations WHERE id = ?", Integer.class, grant.id());
    }

    private int reservationCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM drop_reservations WHERE drop_id = ?", Integer.class, dropId);
    }

    private Long onSaleDrop() throws Exception {
        Instant slot = DropOpenSlots.next();
        String admin = tokens.issue(member("ADMIN"), "ADMIN").value();
        Response created = send(as(admin, post("/api/admin/drops")).contentType(MediaType.APPLICATION_JSON).content("""
                {"title":"운동화","description":"한정판","imageUrl":"https://example.com/a.png",
                 "opensAt":"%s","closesAt":"%s","variants":[
                 {"skuCode":"S230","optionName":"230","priceAmount":%d,"totalQuantity":5},
                 {"skuCode":"S240","optionName":"240","priceAmount":%d,"totalQuantity":5}]}"""
                .formatted(slot, slot.plus(Duration.ofHours(1)), PRICE, PRICE)));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Long id = created.id("$.dropId");
        assertThat(send(as(admin, post("/api/admin/drops/" + id + "/publish"))).status()).isEqualTo(200);
        DropOpenSlots.movePeriod(jdbc, id, Instant.now().minusSeconds(60), Instant.now().plus(Duration.ofHours(1)));
        return id;
    }

    private Long member(String role) {
        String email = UUID.randomUUID() + "@agent.test";
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)"
                + " VALUES (?, 'hash', 'agent-tester', ?, 'ACTIVE', ?, ?)", email, role, now, now);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private String memberToken(Long memberId) {
        return tokens.issue(memberId, "USER").value();
    }

    private Response send(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        return new Response(response.getStatus(), response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer " + token);
    }
}
