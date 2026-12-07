package com.restless.auction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.restless.TestcontainersConfiguration;
import com.restless.auth.infrastructure.JwtTokenProvider;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 경매 대표 이미지 URL (#796). auction_images의 display_order 0 행 하나로 저장한다. */
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@DisplayName("경매 대표 이미지 URL")
class AuctionImageApiTest {
    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider tokenProvider;
    @Autowired JdbcTemplate jdbc;

    String organizer;
    Instant startsAt;
    Instant endsAt;

    @BeforeEach void setUp() {
        // assertInvariants()가 지갑 전체를 보므로 앞선 테스트가 남긴 지갑까지 지운다
        new AuctionFixtures(jdbc).clean();
        organizer = token("ORGANIZER");
        startsAt = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        endsAt = startsAt.plus(1, ChronoUnit.HOURS);
    }

    String token(String role) {
        String email = "auction-image-" + UUID.randomUUID() + "@example.com";
        Timestamp t = Timestamp.from(Instant.now());
        jdbc.update("""
            INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
            VALUES (?, 'hash', ?, ?, 'ACTIVE', ?, ?)
            """, email, "주최자", role, t, t);
        Long id = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return "Bearer " + tokenProvider.issue(id, role).value();
    }

    String body(String imageUrlJson) {
        return """
            {"title":"사인 포스터 경매","itemName":"사인 포스터","itemDescription":"친필 사인",
             "startingPriceAmount":10000,"minimumIncrementAmount":1000,
             "startsAt":"%s","endsAt":"%s"%s}
            """.formatted(startsAt, endsAt, imageUrlJson == null ? "" : ",\"imageUrl\":" + imageUrlJson);
    }

    ResultActions create(String imageUrlJson) throws Exception {
        return mockMvc.perform(post("/api/auctions").header(HttpHeaders.AUTHORIZATION, organizer)
            .contentType(MediaType.APPLICATION_JSON).content(body(imageUrlJson)));
    }

    Long created(String imageUrlJson) throws Exception {
        String res = create(imageUrlJson).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(res, "$.auctionId")).longValue();
    }

    ResultActions update(Long auctionId, String imageUrlJson) throws Exception {
        return mockMvc.perform(patch("/api/auctions/" + auctionId).header(HttpHeaders.AUTHORIZATION, organizer)
            .contentType(MediaType.APPLICATION_JSON).content(body(imageUrlJson)));
    }

    int imageRows(Long auctionId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM auction_images WHERE auction_id = ?", Integer.class, auctionId);
    }

    String storedUrl(Long auctionId) {
        return jdbc.queryForObject(
            "SELECT image_url FROM auction_images WHERE auction_id = ? AND display_order = 0", String.class, auctionId);
    }

    @Test void 등록한_이미지_URL이_display_order_0_행으로_저장되고_목록과_상세에_나온다() throws Exception {
        Long withImage = created("\"https://cdn.example.com/auction/poster.jpg\"");
        startsAt = startsAt.plus(3, ChronoUnit.HOURS);
        endsAt = endsAt.plus(3, ChronoUnit.HOURS);
        Long withoutImage = created(null);
        assertThat(imageRows(withImage)).isEqualTo(1);
        assertThat(storedUrl(withImage)).isEqualTo("https://cdn.example.com/auction/poster.jpg");
        assertThat(imageRows(withoutImage)).isZero();

        mockMvc.perform(get("/api/auctions/" + withImage))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/auction/poster.jpg"));
        mockMvc.perform(get("/api/auctions/" + withoutImage))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.imageUrl").value(nullValue()));
        mockMvc.perform(get("/api/auctions"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[?(@.auctionId == " + withImage + ")].imageUrl")
                .value(contains("https://cdn.example.com/auction/poster.jpg")))
            .andExpect(jsonPath("$.items[?(@.auctionId == " + withoutImage + ")].imageUrl")
                .value(contains(nullValue())));
        new AuctionFixtures(jdbc).assertInvariants();
    }

    @Test void 빈_문자열은_이미지_없음이고_루트_상대_경로는_받는다() throws Exception {
        Long blank = created("\" \"");
        startsAt = startsAt.plus(3, ChronoUnit.HOURS);
        endsAt = endsAt.plus(3, ChronoUnit.HOURS);
        Long relative = created("\"/posters/auction.jpg\"");
        assertThat(imageRows(blank)).isZero();
        assertThat(storedUrl(relative)).isEqualTo("/posters/auction.jpg");
    }

    @Test void 잘못된_이미지_URL은_400이고_경매를_만들지_않는다() throws Exception {
        String tooLong = "\"https://cdn.example.com/" + "a".repeat(501 - "https://cdn.example.com/".length()) + "\"";
        for (String invalid : new String[]{"\"http://cdn.example.com/a.jpg\"", "\"//evil.example.com/a.jpg\"",
                "\"javascript:alert(1)\"", tooLong}) {
            create(invalid)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.details.fields.imageUrl").exists());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auctions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auction_images", Integer.class)).isZero();
    }

    @Test void 시작_전_수정은_대표_이미지를_추가_교체_삭제하고_행은_하나를_넘지_않는다() throws Exception {
        Long id = created(null);

        update(id, "\"https://cdn.example.com/first.jpg\"").andExpect(status().isOk())
            .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/first.jpg"));
        assertThat(imageRows(id)).isEqualTo(1);

        update(id, "\"/posters/second.jpg\"").andExpect(status().isOk())
            .andExpect(jsonPath("$.imageUrl").value("/posters/second.jpg"));
        assertThat(imageRows(id)).isEqualTo(1);
        assertThat(storedUrl(id)).isEqualTo("/posters/second.jpg");

        update(id, "\"javascript:alert(1)\"").andExpect(status().isBadRequest());
        assertThat(storedUrl(id)).isEqualTo("/posters/second.jpg");

        update(id, null).andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value(nullValue()));
        assertThat(imageRows(id)).isZero();
        new AuctionFixtures(jdbc).assertInvariants();
    }

    @Test void 시작된_경매는_이미지도_바꿀_수_없다() throws Exception {
        Long id = created("\"https://cdn.example.com/kept.jpg\"");
        jdbc.update("UPDATE auctions SET starts_at = ? WHERE auction_id = ?",
            java.time.LocalDateTime.ofInstant(Instant.now().minus(1, ChronoUnit.MINUTES), java.time.ZoneOffset.UTC), id);
        update(id, "\"https://cdn.example.com/changed.jpg\"").andExpect(status().isConflict());
        assertThat(storedUrl(id)).isEqualTo("https://cdn.example.com/kept.jpg");
    }

    @Test void 이미지가_있는_경매도_시작_전에_삭제하면_이미지와_함께_사라진다() throws Exception {
        Long id = created("\"https://cdn.example.com/delete.jpg\"");
        mockMvc.perform(delete("/api/auctions/" + id).header(HttpHeaders.AUTHORIZATION, organizer))
            .andExpect(status().isNoContent());
        assertThat(imageRows(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auctions WHERE auction_id = ?", Integer.class, id)).isZero();
    }

    @Test void 경매당_대표_이미지는_DB_UNIQUE로_하나뿐이다() throws Exception {
        Long id = created("\"https://cdn.example.com/only.jpg\"");
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO auction_images (auction_id, image_url, display_order, created_at)
            VALUES (?, 'https://cdn.example.com/dup.jpg', 0, UTC_TIMESTAMP(6))
            """, id)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
