package com.restless.auction;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.TestcontainersConfiguration;
import com.restless.auth.infrastructure.JwtTokenProvider;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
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

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "restless.auction.schedule-guard.enabled=false"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuctionScheduleGuardDisabledTest {

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider tokenProvider;
    @Autowired JdbcTemplate jdbc;

    String organizer;

    @BeforeEach
    void setUp() {
        new AuctionFixtures(jdbc).clean();
        String email = "auction-schedule-off-" + UUID.randomUUID() + "@example.com";
        LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', '주최자', 'ORGANIZER', 'ACTIVE', ?, ?)
                """, email, now, now);
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email=?", Long.class, email);
        organizer = "Bearer " + tokenProvider.issue(userId, "ORGANIZER").value();
    }

    @Test
    void 끄면_겹치는_일정도_등록한다() throws Exception {
        Instant startsAt = Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant endsAt = startsAt.plusSeconds(3600);
        String body = """
                {"title":"경매","itemName":"물품","itemDescription":"설명",
                 "startingPriceAmount":10000,"minimumIncrementAmount":1000,
                 "startsAt":"%s","endsAt":"%s"}
                """.formatted(startsAt, endsAt);

        create(body).andExpect(status().isCreated());
        create(body).andExpect(status().isCreated());
    }

    private org.springframework.test.web.servlet.ResultActions create(String body) throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auctions")
                .header(HttpHeaders.AUTHORIZATION, organizer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }
}
