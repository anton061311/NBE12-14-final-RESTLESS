package com.restless.drop.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.restless.TestcontainersConfiguration;
import com.restless.drop.DropOpenSlots;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 주최자 드롭 등록, 공개, 목록과 주최자 간 차단 (#429). 남의 공연과 남의 드롭은 없는 것과 같은 404다. */
@SpringBootTest(properties = {"restless.ratelimit.enabled=false", "pg.provider=fake",
        "spring.docker.compose.enabled=false", "restless.drop.queue.scheduler.enabled=false"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@DisplayName("주최자 드롭 API (#429)")
class OrganizerDropApiIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private Long organizerA;
    private Long organizerB;
    private Long admin;

    @BeforeEach
    void seed() {
        organizerA = member("ORGANIZER");
        organizerB = member("ORGANIZER");
        admin = member("ADMIN");
    }

    @Test
    @DisplayName("주최자가 등록하면 공연 없이 본인이 드롭 주최자로 저장된다 (#740)")
    void organizerRegistersAsOwnDrop() throws Exception {
        Long dropId = create(organizerA).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT")).andReturn().getResponse().getContentAsString()
                .transform(body -> ((Number) JsonPath.read(body, "$.dropId")).longValue());

        assertThat(jdbc.queryForObject("SELECT organizer_id FROM drops WHERE id = ?", Long.class, dropId))
                .isEqualTo(organizerA);
    }

    @Test
    @DisplayName("관리자가 주최자 API로 등록하면 주최자가 없는 드롭이 되고, 주최자는 공개할 수 없다 (#740)")
    void adminOrganizerApiDropHasNoOrganizer() throws Exception {
        Long dropId = createdDrop(admin);
        assertThat(jdbc.queryForObject("SELECT organizer_id FROM drops WHERE id = ?", Long.class, dropId)).isNull();

        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), organizerA, "ORGANIZER"))
                .andExpect(status().isNotFound());
        assertThat(statusOf(dropId)).isEqualTo("DRAFT");
        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), admin, "ADMIN"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("다른 주최자의 드롭은 공개할 수 없다. 404이고 상태가 그대로다. 본인은 공개할 수 있다")
    void organizerCannotPublishOthersDrop() throws Exception {
        Long dropId = createdDrop(organizerA);

        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), organizerB, "ORGANIZER"))
                .andExpect(status().isNotFound());
        assertThat(statusOf(dropId)).isEqualTo("DRAFT");

        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), organizerA, "ORGANIZER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SCHEDULED"));
    }

    @Test
    @DisplayName("목록은 주최자에게 본인 드롭만, 관리자에게 전체 드롭을 보여 준다. 게시 전 드롭도 포함한다")
    void listShowsOnlyOwnDropsToOrganizer() throws Exception {
        Long mine = createdDrop(organizerA);
        Long others = createdDrop(organizerB);

        List<Number> forA = JsonPath.read(listAs(organizerA, "ORGANIZER"), "$.items[*].dropId");
        assertThat(forA).extracting(Number::longValue).containsExactly(mine);

        List<Number> forAdmin = JsonPath.read(listAs(admin, "ADMIN"), "$.items[*].dropId");
        assertThat(forAdmin).extracting(Number::longValue).contains(mine, others);
    }

    @Test
    @DisplayName("관리자는 다른 주최자의 드롭을 공개할 수 있다. 드롭 주최자는 그대로다")
    void adminManagesAnyOrganizersDrop() throws Exception {
        Long dropId = createdDrop(organizerB);

        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), admin, "ADMIN"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT organizer_id FROM drops WHERE id = ?", Long.class, dropId))
                .isEqualTo(organizerB);
    }

    @Test
    @DisplayName("관리자 API로 등록한 드롭은 주최자가 없고, 주최자는 공개할 수 없다")
    void adminApiDropIsNotManageableByOrganizer() throws Exception {
        Long dropId = JsonPath.<Number>read(mvc.perform(as(post("/api/admin/drops"), admin, "ADMIN")
                        .contentType(MediaType.APPLICATION_JSON).content(dropJson()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.dropId").longValue();
        assertThat(jdbc.queryForObject("SELECT organizer_id FROM drops WHERE id = ?", Long.class, dropId)).isNull();

        mvc.perform(as(post("/api/organizer/drops/" + dropId + "/publish"), organizerA, "ORGANIZER"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("주최자 오픈 시각은 08시부터 22시까지 00분, 30분만 된다. 관리자 등록은 시간대 제한 없이 00분, 30분만 된다 (#438, #706, #807)")
    void organizerOpenHourRule() throws Exception {
        LocalDate tomorrow = LocalDate.now(KST).plusDays(1);
        for (LocalTime ok : new LocalTime[] {LocalTime.of(8, 0), LocalTime.of(10, 30), LocalTime.of(22, 0)}) {
            mvc.perform(as(post("/api/organizer/drops"), organizerA, "ORGANIZER").contentType(MediaType.APPLICATION_JSON)
                            .content(dropJson(tomorrow.atTime(ok).atZone(KST).toInstant())))
                    .andExpect(status().isCreated());
        }
        for (LocalTime bad : new LocalTime[] {LocalTime.of(7, 30), LocalTime.of(22, 30), LocalTime.of(23, 0),
                LocalTime.of(10, 15), LocalTime.of(10, 0, 1)}) {
            mvc.perform(as(post("/api/organizer/drops"), organizerA, "ORGANIZER").contentType(MediaType.APPLICATION_JSON)
                            .content(dropJson(tomorrow.atTime(bad).atZone(KST).toInstant())))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(as(post("/api/admin/drops"), admin, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content(dropJson(tomorrow.atTime(3, 0).atZone(KST).toInstant())))
                .andExpect(status().isCreated());
        for (LocalTime bad : new LocalTime[] {LocalTime.of(3, 15), LocalTime.of(3, 30, 1)}) {
            mvc.perform(as(post("/api/admin/drops"), admin, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                            .content(dropJson(tomorrow.atTime(bad).atZone(KST).toInstant())))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(as(post("/api/admin/drops"), admin, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content(dropJson(tomorrow.atTime(3, 30).atZone(KST).toInstant().plusNanos(1000))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("취소되지 않은 드롭이 쓰는 오픈 시각은 주최자, 관리자, 관리자 API 모두 다시 쓸 수 없다. 게시 전 드롭도 시각을 차지한다 (#807)")
    void openTimeBelongsToOneDrop() throws Exception {
        Instant opens = DropOpenSlots.next();
        Long first = createdDrop(organizerA, opens);
        assertThat(statusOf(first)).isEqualTo("DRAFT");

        create(organizerB, "ORGANIZER", opens).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        create(admin, "ADMIN", opens).andExpect(status().isBadRequest());
        mvc.perform(as(post("/api/admin/drops"), admin, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content(dropJson(opens)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(as(post("/api/organizer/drops/" + first + "/publish"), organizerA, "ORGANIZER"))
                .andExpect(status().isOk());
        create(organizerB, "ORGANIZER", opens).andExpect(status().isBadRequest());
        jdbc.update("UPDATE drops SET status = 'CLOSED' WHERE id = ?", first);
        create(organizerB, "ORGANIZER", opens).andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM drops WHERE opens_at = ?", Integer.class, Timestamp.from(opens)))
                .isEqualTo(1);
        createdDrop(organizerB, DropOpenSlots.next());
    }

    @Test
    @DisplayName("취소된 드롭의 오픈 시각은 다시 쓸 수 있다 (#807)")
    void cancelledDropFreesOpenTime() throws Exception {
        Instant opens = DropOpenSlots.next();
        Long cancelled = createdDrop(organizerA, opens);
        jdbc.update("UPDATE drops SET status = 'CANCELLED' WHERE id = ?", cancelled);

        Long reused = createdDrop(organizerB, opens);
        assertThat(reused).isNotEqualTo(cancelled);
        create(admin, "ADMIN", opens).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("일반 회원은 주최자 드롭 API를 쓸 수 없다")
    void userIsForbidden() throws Exception {
        Long user = member("USER");
        mvc.perform(as(get("/api/organizer/drops"), user, "USER")).andExpect(status().isForbidden());
        create(user, "USER").andExpect(status().isForbidden());
    }

    private ResultActions create(Long actor) throws Exception {
        String role = jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, actor);
        return create(actor, role);
    }

    private ResultActions create(Long actor, String role) throws Exception {
        return create(actor, role, DropOpenSlots.next());
    }

    private ResultActions create(Long actor, String role, Instant opens) throws Exception {
        return mvc.perform(as(post("/api/organizer/drops"), actor, role)
                .contentType(MediaType.APPLICATION_JSON).content(dropJson(opens)));
    }

    private Long createdDrop(Long actor) throws Exception {
        String body = create(actor).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.<Number>read(body, "$.dropId").longValue();
    }

    private Long createdDrop(Long actor, Instant opens) throws Exception {
        String role = jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, actor);
        String body = create(actor, role, opens).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.<Number>read(body, "$.dropId").longValue();
    }

    private String listAs(Long actor, String role) throws Exception {
        return mvc.perform(as(get("/api/organizer/drops"), actor, role)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, Long actor, String role) {
        return request.with(jwt().jwt(token -> token.subject(actor.toString()))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private String statusOf(Long dropId) {
        return jdbc.queryForObject("SELECT status FROM drops WHERE id = ?", String.class, dropId);
    }

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 주최자 오픈 시각은 08~22시, 00분이나 30분이고 다른 드롭이 쓰지 않아야 한다 (#438, #706, #807). */
    private static String dropJson() {
        return dropJson(DropOpenSlots.next());
    }

    private static String dropJson(Instant opens) {
        return """
                {"title":"주최자 드롭","description":"설명","imageUrl":"https://example.com/a.png",
                 "opensAt":"%s","closesAt":"%s",
                 "variants":[{"skuCode":"M","optionName":"M","priceAmount":1000,"totalQuantity":3}]}"""
                .formatted(opens, opens.plus(Duration.ofHours(2)));
    }

    private Long member(String role) {
        String email = UUID.randomUUID() + "@organizer-drop.test";
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', 'organizer-drop', ?, 'ACTIVE', ?, ?)""", email, role, now, now);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }
}
