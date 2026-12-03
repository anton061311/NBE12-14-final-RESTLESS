package com.restless.concert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.restless.TestcontainersConfiguration;
import com.restless.concert.domain.Venue;
import com.restless.concert.domain.VenueLayout;
import com.restless.member.domain.Member;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 공연 대표 이미지 URL (#796). 등록, 수정, 주최자 조회, 고객 목록과 상세. */
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.docker.compose.enabled=false"})
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
@Transactional
@DisplayName("공연 대표 이미지 URL")
class ConcertImageUrlApiTest {
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mockMvc;
    private Long ownerId;
    private Long venueId;
    private Long layoutId;

    @BeforeEach
    void setUp() {
        Member member = Member.register(UUID.randomUUID() + "@example.com", "hash", "member", Instant.now());
        entityManager.persist(member);
        entityManager.flush();
        jdbc.update("UPDATE users SET role='ORGANIZER' WHERE id=?", member.getId());
        ownerId = member.getId();
        Venue venue = Venue.create("Hall", "Seoul", "Asia/Seoul", "ACTIVE", Instant.now());
        entityManager.persist(venue);
        venueId = venue.getId();
        VenueLayout layout = VenueLayout.create(venueId, UUID.randomUUID().toString().substring(0, 20), 1,
                "기본 배치", "PUBLISHED", Instant.now());
        entityManager.persist(layout);
        layoutId = layout.getId();
        entityManager.flush();
        entityManager.clear();
    }

    private RequestPostProcessor owner() {
        return jwt().jwt(token -> token.subject(ownerId.toString()))
                .authorities(new SimpleGrantedAuthority("ROLE_ORGANIZER"));
    }

    private String createBody(String imageUrlJson) {
        return "{\"venueId\":" + venueId + ",\"layoutId\":" + layoutId + ",\"title\":\"봄 공연\""
                + (imageUrlJson == null ? "" : ",\"imageUrl\":" + imageUrlJson) + "}";
    }

    private long create(String imageUrlJson) throws Exception {
        String response = mockMvc.perform(post("/api/organizer/concerts").with(owner())
                        .contentType("application/json").content(createBody(imageUrlJson)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.concertId")).longValue();
    }

    private String storedImageUrl(long concertId) {
        entityManager.flush();
        return jdbc.queryForObject("SELECT image_url FROM concerts WHERE id=?", String.class, concertId);
    }

    @Test
    @DisplayName("등록한 이미지 URL이 주최자 상세와 목록, 공개 뒤 고객 목록과 상세에 나온다")
    void createdImageUrlAppearsInOrganizerAndCustomerViews() throws Exception {
        long concertId = create("\"https://cdn.example.com/posters/spring.jpg\"");
        assertThat(storedImageUrl(concertId)).isEqualTo("https://cdn.example.com/posters/spring.jpg");
        entityManager.clear();

        mockMvc.perform(get("/api/organizer/concerts/{id}", concertId).with(owner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/posters/spring.jpg"));
        mockMvc.perform(get("/api/organizer/concerts").with(owner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.concertId == " + concertId + ")].imageUrl")
                        .value(contains("https://cdn.example.com/posters/spring.jpg")));

        // 공개 절차(회차, 가격)는 이 테스트의 관심사가 아니라 공개 여부만 바꾼다.
        jdbc.update("UPDATE concerts SET is_published = TRUE, ever_published = TRUE WHERE id=?", concertId);
        entityManager.clear();
        mockMvc.perform(get("/api/concerts/{id}", concertId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/posters/spring.jpg"));
        mockMvc.perform(get("/api/concerts").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.concertId == " + concertId + ")].imageUrl")
                        .value(contains("https://cdn.example.com/posters/spring.jpg")));
    }

    @Test
    @DisplayName("V20261203_1000 마이그레이션이 공연과 팬미팅에 NULL 가능한 VARCHAR(500) image_url을 만든다")
    void migrationAddsNullableImageUrlColumns() {
        for (String table : new String[]{"concerts", "fan_meeting_events"}) {
            var column = jdbc.queryForMap("""
                    SELECT DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'image_url'
                    """, table);
            assertThat(column.get("DATA_TYPE")).as(table).isEqualTo("varchar");
            assertThat(((Number) column.get("CHARACTER_MAXIMUM_LENGTH")).intValue()).as(table).isEqualTo(500);
            assertThat(column.get("IS_NULLABLE")).as(table).isEqualTo("YES");
        }
    }

    @Test
    @DisplayName("이미지 없이 등록하거나 빈 문자열을 보내면 null로 저장하고 응답에도 null로 나온다")
    void missingOrBlankImageUrlIsStoredAsNull() throws Exception {
        long withoutField = create(null);
        long blank = create("\"   \"");
        assertThat(storedImageUrl(withoutField)).isNull();
        assertThat(storedImageUrl(blank)).isNull();
        entityManager.clear();
        mockMvc.perform(get("/api/organizer/concerts/{id}", blank).with(owner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageUrl").value(nullValue()));
    }

    @Test
    @DisplayName("루트 상대 경로는 받고, http, //, javascript:, 501자는 400으로 거절한다")
    void validatesImageUrlFormat() throws Exception {
        long relative = create("\"/posters/a.jpg\"");
        assertThat(storedImageUrl(relative)).isEqualTo("/posters/a.jpg");
        String tooLong = "\"https://cdn.example.com/" + "a".repeat(501 - "https://cdn.example.com/".length()) + "\"";
        for (String invalid : new String[]{"\"http://cdn.example.com/a.jpg\"", "\"//evil.example.com/a.jpg\"",
                "\"javascript:alert(1)\"", tooLong}) {
            mockMvc.perform(post("/api/organizer/concerts").with(owner())
                            .contentType("application/json").content(createBody(invalid)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.details.fields.imageUrl").exists());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE seller_id=?", Integer.class, ownerId))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("수정은 전체 값을 받는다. 새 URL로 바꾸고, 빼거나 비우면 지우며, 잘못된 URL은 400이고 값을 바꾸지 않는다")
    void updateReplacesOrClearsImageUrl() throws Exception {
        long concertId = create("\"https://cdn.example.com/old.jpg\"");
        String path = "/api/organizer/concerts/{id}";

        mockMvc.perform(put(path, concertId).with(owner()).contentType("application/json")
                        .content("{\"title\":\"봄 공연\",\"imageUrl\":\"/posters/new.jpg\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value("/posters/new.jpg"));
        assertThat(storedImageUrl(concertId)).isEqualTo("/posters/new.jpg");

        mockMvc.perform(put(path, concertId).with(owner()).contentType("application/json")
                        .content("{\"title\":\"봄 공연\",\"imageUrl\":\"http://cdn.example.com/x.jpg\"}"))
                .andExpect(status().isBadRequest());
        assertThat(storedImageUrl(concertId)).isEqualTo("/posters/new.jpg");

        mockMvc.perform(put(path, concertId).with(owner()).contentType("application/json")
                        .content("{\"title\":\"봄 공연\",\"imageUrl\":\"\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value(nullValue()));
        assertThat(storedImageUrl(concertId)).isNull();

        mockMvc.perform(put(path, concertId).with(owner()).contentType("application/json")
                        .content("{\"title\":\"봄 공연\",\"imageUrl\":\"https://cdn.example.com/again.jpg\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put(path, concertId).with(owner()).contentType("application/json")
                        .content("{\"title\":\"봄 공연\"}"))
                .andExpect(status().isOk());
        assertThat(storedImageUrl(concertId)).isNull();
    }
}
