package com.restless.auction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.restless.TestcontainersConfiguration;
import com.restless.auth.infrastructure.JwtTokenProvider;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "restless.auction.schedule-guard.enabled=true",
        "restless.auction.schedule-guard.gap=30m"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuctionScheduleGuardTest {

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider tokenProvider;
    @Autowired JdbcTemplate jdbc;

    String organizer;
    String anotherOrganizer;
    Instant startsAt;
    Instant endsAt;

    @BeforeEach
    void setUp() {
        new AuctionFixtures(jdbc).clean();
        organizer = token("ORGANIZER");
        anotherOrganizer = token("ORGANIZER");
        startsAt = Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        endsAt = startsAt.plusSeconds(3600);
    }

    @Test
    void 겹치는_등록은_409이고_정확히_30분_간격은_허용한다() throws Exception {
        create(organizer, startsAt, endsAt).andExpect(status().isCreated());

        create(anotherOrganizer, endsAt.plusSeconds(1800), endsAt.plusSeconds(5400))
                .andExpect(status().isCreated());
        create(anotherOrganizer, startsAt.plusSeconds(1800), endsAt.plusSeconds(1800))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AUCTION_SCHEDULE_CONFLICT"))
                .andExpect(jsonPath("$.message").value("다른 경매와 시간이 겹칩니다. 앞뒤 경매와 30분 이상 띄워 주세요."));
    }

    @Test
    void 다른_주최자의_경매도_겹침_검사에_포함한다() throws Exception {
        create(organizer, startsAt, endsAt).andExpect(status().isCreated());

        create(anotherOrganizer, startsAt.plusSeconds(600), endsAt.plusSeconds(600))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AUCTION_SCHEDULE_CONFLICT"));
    }

    @Test
    void CLOSED_경매는_겹침_검사에서_제외한다() throws Exception {
        AuctionFixtures fixtures = new AuctionFixtures(jdbc);
        Long sellerId = fixtures.user("ORGANIZER");
        Long closedAuction = fixtures.auction(sellerId, startsAt, endsAt);
        jdbc.update("UPDATE auctions SET status='CLOSED' WHERE auction_id=?", closedAuction);

        create(organizer, startsAt, endsAt).andExpect(status().isCreated());
    }

    @Test
    void 시각을_바꾸지_않는_수정은_기존_겹침이_있어도_허용한다() throws Exception {
        Long auctionId = createdId(create(organizer, startsAt, endsAt).andExpect(status().isCreated()).andReturn());
        AuctionFixtures fixtures = new AuctionFixtures(jdbc);
        Long sellerId = fixtures.user("ORGANIZER");
        fixtures.auction(sellerId, startsAt.plusSeconds(300), endsAt.plusSeconds(300));

        mockMvc.perform(patch("/api/auctions/{id}", auctionId)
                        .header(HttpHeaders.AUTHORIZATION, organizer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("수정한 제목", startsAt, endsAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("수정한 제목"));
    }

    @Test
    void 시각을_바꾸는_수정이_겹치면_409다() throws Exception {
        Long auctionId = createdId(create(organizer, startsAt, endsAt).andExpect(status().isCreated()).andReturn());
        Instant requestedStart = startsAt.plusSeconds(4 * 3600L);
        Instant requestedEnd = requestedStart.plusSeconds(3600);
        AuctionFixtures fixtures = new AuctionFixtures(jdbc);
        fixtures.auction(fixtures.user("ORGANIZER"), requestedStart, requestedEnd);

        mockMvc.perform(patch("/api/auctions/{id}", auctionId)
                        .header(HttpHeaders.AUTHORIZATION, organizer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("제목", requestedStart, requestedEnd)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AUCTION_SCHEDULE_CONFLICT"));
    }

    @Test
    void 동시에_겹치는_등록을_보내면_정확히_하나만_성공한다() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> first = executor.submit(() -> {
                start.await();
                return create(organizer, startsAt, endsAt).andReturn().getResponse().getStatus();
            });
            Future<Integer> second = executor.submit(() -> {
                start.await();
                return create(anotherOrganizer, startsAt, endsAt).andReturn().getResponse().getStatus();
            });
            start.countDown();

            List<Integer> statuses = List.of(first.get(), second.get());
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auctions WHERE starts_at=?", Integer.class,
                    Timestamp.from(startsAt))).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.ResultActions create(String bearer, Instant start, Instant end)
            throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auctions")
                .header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("경매", start, end)));
    }

    private String body(String title, Instant start, Instant end) {
        return """
                {"title":"%s","itemName":"물품","itemDescription":"설명",
                 "startingPriceAmount":10000,"minimumIncrementAmount":1000,
                 "startsAt":"%s","endsAt":"%s"}
                """.formatted(title, start, end);
    }

    private Long createdId(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.auctionId")).longValue();
    }

    private String token(String role) {
        String email = "auction-schedule-" + UUID.randomUUID() + "@example.com";
        LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', ?, ?, 'ACTIVE', ?, ?)
                """, email, "주최자", role, now, now);
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email=?", Long.class, email);
        return "Bearer " + tokenProvider.issue(userId, role).value();
    }
}
