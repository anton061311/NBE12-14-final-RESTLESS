package com.restless.concert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.TestcontainersConfiguration;
import com.restless.concert.domain.Venue;
import com.restless.concert.domain.VenueLayout;
import com.restless.concert.domain.Concert;
import com.restless.concert.domain.LayoutSeat;
import com.restless.concert.domain.LayoutSeatId;
import com.restless.concert.domain.VenueSeat;
import com.restless.concert.domain.VenueSection;
import com.restless.concert.domain.ConcertSectionPrice;
import com.restless.concert.domain.Performance;
import com.restless.ticketing.domain.TicketSeat;
import com.restless.member.domain.Member;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.LocalDate;
import java.math.BigDecimal;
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

@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.docker.compose.enabled=false"})
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
@Transactional
@DisplayName("주최자 공연 등록과 관리 권한")
class OrganizerConcertApiTest {
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mockMvc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired org.testcontainers.mysql.MySQLContainer mysql;
    private Long ownerId;
    private Long otherId;
    private Long adminId;
    private Long userId;
    private Long venueId;
    private Long customerId;

    @BeforeEach
    void setUp() {
        ownerId = member("ORGANIZER");
        otherId = member("ORGANIZER");
        adminId = member("ADMIN");
        userId = member("USER");
        customerId = member("USER");
        Venue venue = Venue.create("Hall", "Seoul", "Asia/Seoul", "ACTIVE", Instant.now());
        entityManager.persist(venue);
        venueId = venue.getId();
        entityManager.flush();
        entityManager.clear();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CREATE_CREATE", "UPDATE_UPDATE", "CREATE_UPDATE"})
    void openingTimeIsExclusiveAcrossConcurrentOrganizers(String mode) throws Exception {
        Long layout = layoutFor(venueId);
        Long firstId = concertWithPeriod(null, null, layout, false);
        Long secondId = concertWithPeriod(null, null, layout, false);
        jdbc.update("UPDATE concerts SET seller_id=? WHERE id=?", otherId, secondId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String target = "2037-01-01T00:00:00Z";
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> first = () -> {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return openingRequest(mode.startsWith("CREATE"), ownerId, firstId, layout, target);
            };
            java.util.concurrent.Callable<Integer> second = () -> {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return openingRequest(mode.endsWith("CREATE"), otherId, secondId, layout, target);
            };
            var a = pool.submit(first); var b = pool.submit(second);
            var statuses = java.util.List.of(a.get(20, java.util.concurrent.TimeUnit.SECONDS), b.get(20, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(statuses.stream().filter(x -> x == 200 || x == 201).count()).isEqualTo(1);
            assertThat(statuses).contains(400);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE booking_opens_at=? AND deleted_at IS NULL", Integer.class,
                    java.sql.Timestamp.from(Instant.parse(target)))).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE FROM concerts WHERE seller_id IN (?,?)", ownerId, otherId);
        }
    }

    @Test
    void openingTimeValidationPreservesLegacyData() throws Exception {
        Long layout = layoutFor(venueId);
        Long id = concertWithPeriod(null, null, layout, false);
        Long duplicate = concertWithPeriod(null, null, layout, false);
        // Legacy duplicate times remain usable for an unchanged replay.
        assertThat(openingRequest(false, ownerId, id, layout, OPENS)).isEqualTo(200);
        assertThat(openingRequest(true, otherId, id, layout, OPENS)).isEqualTo(400);
        for (String time : new String[]{"2037-01-01T00:01:00Z", "2037-01-01T00:30:01Z", "2037-01-01T00:30:00.001Z"}) {
            assertThat(openingRequest(true, ownerId, id, layout, time)).isEqualTo(400);
            assertThat(openingRequest(false, ownerId, id, layout, time)).isEqualTo(400);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE id IN (?,?) AND booking_opens_at=?", Integer.class,
                id, duplicate, java.sql.Timestamp.from(Instant.parse(OPENS)))).isEqualTo(2);
    }

    @Test
    void cancelledConcertOpeningCanBeReusedForCreateAndChange() throws Exception {
        Long layout = layoutFor(venueId);
        Long cancelled = concertWithPeriod(null, null, layout, false);
        Long changing = concertWithPeriod(null, null, layout, false);
        String reused = "2037-02-01T00:00:00Z";
        jdbc.update("UPDATE concerts SET status='CANCELLED', booking_opens_at=? WHERE id=?",
                java.sql.Timestamp.from(Instant.parse(reused)), cancelled);
        assertThat(openingRequest(false, ownerId, changing, layout, reused)).isEqualTo(200);
        entityManager.flush();
        assertThat(openingRequest(true, otherId, changing, layout, reused)).isEqualTo(400);
        jdbc.update("UPDATE concerts SET booking_opens_at=? WHERE id=?",
                java.sql.Timestamp.from(Instant.parse("2037-02-01T01:00:00Z")), changing);
        assertThat(openingRequest(true, otherId, changing, layout, reused)).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE booking_opens_at=? AND status='CANCELLED'", Integer.class,
                java.sql.Timestamp.from(Instant.parse(reused)))).isEqualTo(1);
    }

    private int openingRequest(boolean create, Long actorId, Long id, Long layout, String time) throws Exception {
        if (create) return mockMvc.perform(post("/api/organizer/concerts").with(actor(actorId, "ORGANIZER"))
                .contentType("application/json").content("{\"venueId\":" + venueId + ",\"layoutId\":" + layout
                        + ",\"title\":\"오픈 경합\",\"bookingOpensAt\":\"" + time + "\"}"))
                .andReturn().getResponse().getStatus();
        return mockMvc.perform(put("/api/organizer/concerts/{id}/booking-opens-at", id).with(actor(actorId, "ORGANIZER"))
                .contentType("application/json").content("{\"bookingOpensAt\":\"" + time + "\"}"))
                .andReturn().getResponse().getStatus();
    }

    private Long member(String role) {
        Member member = Member.register(UUID.randomUUID() + "@example.com", "hash", "member", Instant.now());
        entityManager.persist(member);
        entityManager.flush();
        jdbc.update("UPDATE users SET role=? WHERE id=?", role, member.getId());
        return member.getId();
    }

    private RequestPostProcessor actor(Long id, String role) {
        return jwt().jwt(token -> token.subject(id.toString()))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Test
    void previewsVenueLayoutSeatsWithAuthorization() throws Exception {
        Long layout = layoutFor(venueId);
        addSellableSeat(layout);
        entityManager.flush();
        String path = "/api/organizer/venues/{venueId}/layouts/{layoutId}/seats";
        mockMvc.perform(get(path, venueId, layout).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].posX").exists())
                .andExpect(jsonPath("$[0].sectionLabel").exists());
        mockMvc.perform(get(path, venueId, layout).with(actor(userId, "USER"))).andExpect(status().isForbidden());
        mockMvc.perform(get(path, venueId, layout)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path, venueId + 999999, layout).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNotFound());
    }

    @Test
    void listsVenuesAndTheirLayoutsForOrganizers() throws Exception {
        jdbc.update("INSERT INTO venues (name, address, timezone, status, created_at) VALUES ('Archived Hall', 'address', 'Asia/Seoul', 'ARCHIVED', UTC_TIMESTAMP(6))");
        Long first = layoutFor(venueId);
        Long second = layoutFor(venueId);
        addSellableSeat(first);
        entityManager.flush();
        mockMvc.perform(get("/api/organizer/venues").with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name == 'Archived Hall')]").isEmpty())
                .andExpect(jsonPath("$[?(@.venueId == " + venueId + ")].name").value(org.hamcrest.Matchers.hasItem("Hall")))
                .andExpect(jsonPath("$[?(@.venueId == " + venueId + ")].layouts[0].layoutId").value(org.hamcrest.Matchers.hasItem(first.intValue())))
                .andExpect(jsonPath("$[?(@.venueId == " + venueId + ")].layouts[1].layoutId").value(org.hamcrest.Matchers.hasItem(second.intValue())))
                .andExpect(jsonPath("$[?(@.venueId == " + venueId + ")].layouts[0].sellableSeats").value(org.hamcrest.Matchers.hasItem(1)));
        mockMvc.perform(get("/api/organizer/venues").with(actor(userId, "USER"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/organizer/venues")).andExpect(status().isUnauthorized());
    }


    @Test
    @DisplayName("주최자의 공연 등록은 로그인한 회원을 소유자로 저장하고 공개 전에는 고객 조회에 노출하지 않는다")
    void createsConcertOwnedByAuthenticatedOrganizer() throws Exception {
        Long selectedLayout = layoutFor(venueId);
        String body = "{\"venueId\":" + venueId + ",\"layoutId\":" + selectedLayout + ",\"title\":\"봄 공연\",\"sellerId\":" + otherId
                + ",\"description\":\"공연 소개\",\"periodStartDate\":\"2027-03-01\",\"periodEndDate\":\"2027-03-03\",\"durationMinutes\":120"
                + ",\"bookingOpensAt\":\"2027-02-20T00:00:00Z\"}";
        var result = mockMvc.perform(post("/api/organizer/concerts").with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.organizerId").value(ownerId))
                .andExpect(jsonPath("$.venueId").value(venueId)).andExpect(jsonPath("$.layoutId").value(selectedLayout)).andExpect(jsonPath("$.published").value(false)).andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andExpect(jsonPath("$.venueName").value("Hall")).andExpect(jsonPath("$.venueAddress").value("Seoul"))
                .andExpect(jsonPath("$.description").value("공연 소개")).andExpect(jsonPath("$.periodStartDate").value("2027-03-01"))
                .andExpect(jsonPath("$.periodEndDate").value("2027-03-03")).andExpect(jsonPath("$.durationMinutes").value(120))
                .andExpect(jsonPath("$.bookingOpensAt").value("2027-02-20T00:00:00Z"))
                .andReturn();
        Number concertId = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.concertId");
        entityManager.flush();
        entityManager.clear();
        assertThat(jdbc.queryForObject("SELECT seller_id FROM concerts WHERE id=?", Long.class, concertId.longValue())).isEqualTo(ownerId);
        mockMvc.perform(get("/api/concerts/{id}", concertId.longValue())).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/concerts/{id}/performances", concertId.longValue())).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/concerts")).andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(0));
        mockMvc.perform(get("/api/organizer/concerts/{id}", concertId.longValue()).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.organizerId").value(ownerId));
        mockMvc.perform(get("/api/organizer/concerts/{id}", concertId.longValue()).with(actor(adminId, "ADMIN")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/organizer/concerts/{id}", concertId.longValue()).with(actor(otherId, "ORGANIZER")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/organizer/concerts/{id}", Long.MAX_VALUE).with(actor(otherId, "ORGANIZER")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("인증·역할과 활성 회원을 확인하고 관리자의 등록도 허용한다")
    void checksAccessAndAllowsAdminCreation() throws Exception {
        String body = "{\"venueId\":" + venueId + ",\"layoutId\":" + layoutFor(venueId) + ",\"title\":\"공연\"}";
        mockMvc.perform(post("/api/organizer/concerts").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/organizer/concerts").with(actor(userId, "USER"))
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/organizer/concerts").with(actor(userId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/organizer/concerts").with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(body)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.organizerId").value(adminId));
    }

    @Test
    @DisplayName("공연장과 제목 입력 오류는 등록하지 않는다")
    void rejectsInvalidVenueAndTitle() throws Exception {
        for (String body : new String[]{"{}", "{\"venueId\":0,\"title\":\"공연\"}",
                "{\"venueId\":" + venueId + ",\"title\":\"  \"}",
                "{\"venueId\":" + venueId + ",\"title\":\"" + "가".repeat(201) + "\"}"}) {
            mockMvc.perform(post("/api/organizer/concerts").with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        mockMvc.perform(post("/api/organizer/concerts").with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content("{\"venueId\":9223372036854775807,\"layoutId\":1,\"title\":\"공연\"}"))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE seller_id=?", Integer.class, ownerId)).isZero();
    }

    @Test
    @DisplayName("공연 기간은 시작·종료를 함께 입력하고 순서를 지키며 소요 시간은 양수다")
    void rejectsInvalidPeriodAndDuration() throws Exception {
        for (String extra : new String[]{",\"periodStartDate\":\"2027-03-01\"",
                ",\"periodStartDate\":\"2027-03-03\",\"periodEndDate\":\"2027-03-01\"",
                ",\"durationMinutes\":0", ",\"durationMinutes\":-1"}) {
            String body = "{\"venueId\":" + venueId + ",\"title\":\"공연\"" + extra + "}";
            mockMvc.perform(post("/api/organizer/concerts").with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE seller_id=?", Integer.class, ownerId)).isZero();
    }

    private Long concertWithPeriod(LocalDate start, LocalDate end) {
        return concertWithPeriod(start, end, layoutFor(venueId));
    }

    private Long concertWithPeriod(LocalDate start, LocalDate end, Long layoutId) {
        return concertWithPeriod(start, end, layoutId, true);
    }

    private Long concertWithPeriod(LocalDate start, LocalDate end, Long layoutId, boolean withPrice) {
        Concert concert = Concert.createDraft(venueId, ownerId, "공연", "SCHEDULED", Instant.now(), null, start, end, 120, layoutId,
                Instant.parse(OPENS));
        entityManager.persist(concert);
        entityManager.flush();
        if (withPrice) {
            entityManager.persist(ConcertSectionPrice.create(concert.getId(), "A", "R", 100L));
            entityManager.flush();
        }
        return concert.getId();
    }

    private Long layoutFor(Long id) {
        VenueLayout layout = VenueLayout.create(id, UUID.randomUUID().toString().substring(0, 20), 1,
                "기본 배치", "PUBLISHED", Instant.now());
        entityManager.persist(layout);
        entityManager.flush();
        return layout.getId();
    }

    private void addSellableSeat(Long layoutId) {
        VenueSection section = VenueSection.create(venueId, UUID.randomUUID().toString().substring(0, 8), "A", "1F", "ACTIVE");
        entityManager.persist(section);
        VenueSeat seat = VenueSeat.create(venueId, section.getId(), "1", "1", false, "ACTIVE");
        entityManager.persist(seat);
        entityManager.persist(LayoutSeat.create(new LayoutSeatId(layoutId, seat.getId()), venueId, "A", "1", "1", BigDecimal.ZERO, BigDecimal.ZERO, true));
        entityManager.flush();
    }

    /** concertWithPeriod가 만드는 공연의 예매 오픈 시각 */
    private static final String OPENS = "2027-02-20T00:00:00Z";

    private String performanceBody(String startsAt, String closesAt, int maximum) {
        return "{\"startsAt\":\"" + startsAt + "\",\"bookingClosesAt\":\"" + closesAt
                + "\",\"maxTicketsPerUser\":" + maximum + "}";
    }

    @Test
    @DisplayName("공연장·배치 변경은 다른 공연장의 배치, 회차가 있는 공연, 공개 공연을 거절한다")
    void venueLayoutChangeGuards() throws Exception {
        Long layoutId = layoutFor(venueId), newLayout = layoutFor(venueId);
        Venue other = Venue.create("Other", "Busan", "Asia/Seoul", "ACTIVE", Instant.now());
        entityManager.persist(other);
        Long foreignLayout = layoutFor(other.getId());
        Long withPerformance = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        Long published = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String path = "/api/organizer/concerts/{id}/venue-layout", body = "{\"venueId\":" + venueId + ",\"layoutId\":";
        mockMvc.perform(put(path, withPerformance).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body + foreignLayout + "}")).andExpect(status().isNotFound());
        entityManager.persist(Performance.create(withPerformance, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 2, "SCHEDULED"));
        entityManager.flush();
        jdbc.update("UPDATE concerts SET is_published=TRUE, ever_published=TRUE WHERE id=?", published);
        entityManager.clear();
        for (Long id : java.util.List.of(withPerformance, published)) {
            mockMvc.perform(put(path, id).with(actor(adminId, "ADMIN")).contentType("application/json")
                    .content(body + newLayout + "}")).andExpect(status().isBadRequest());
            assertThat(jdbc.queryForObject("SELECT layout_id FROM concerts WHERE id=?", Long.class, id)).isEqualTo(layoutId);
        }
    }

    @Test
    @DisplayName("공연장·배치를 실제로 바꾸면 공통 가격을 지우고 같은 값 재제출은 유지한다")
    void venueLayoutChangeClearsPrices() throws Exception {
        Long oldLayout = layoutFor(venueId);
        Long newLayout = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), oldLayout);
        String path = "/api/organizer/concerts/{id}/venue-layout";
        String same = "{\"venueId\":" + venueId + ",\"layoutId\":" + oldLayout + "}";
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json").content(same)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concert_section_prices WHERE concert_id=?", Integer.class, concertId)).isEqualTo(1);
        String changed = "{\"venueId\":" + venueId + ",\"layoutId\":" + newLayout + "}";
        mockMvc.perform(put(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json").content(changed)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concert_section_prices WHERE concert_id=?", Integer.class, concertId)).isZero();
    }

    @Test
    @DisplayName("회차 없는 초안 공연은 소유자가 삭제하고 다른 주최자는 404다")
    void draftConcertDeletionChecksOwnership() throws Exception {
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutFor(venueId));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", concertId)
                .with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", concertId)
                .with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE id=? AND deleted_at IS NOT NULL", Integer.class, concertId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concert_section_prices WHERE concert_id=?", Integer.class, concertId)).isZero();
    }

    @Test
    @DisplayName("회차가 있는 초안 삭제는 공연과 회차를 숨기고 판매 좌석을 정리한다")
    void draftConcertDeletionCascadesToPerformances() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        var response = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isCreated()).andReturn();
        long performanceId = ((Number) com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(), "$.performanceId")).longValue();
        mockMvc.perform(delete("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
        entityManager.flush(); entityManager.clear();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE id=? AND deleted_at IS NOT NULL", Integer.class, performanceId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats WHERE performance_id=?", Integer.class, performanceId)).isZero();
        mockMvc.perform(get("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/concerts/{id}", concertId)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("삭제한 회차는 겹침 검사에서 제외된다")
    void deletedPerformanceDoesNotBlockSameSchedule() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String path = "/api/organizer/concerts/{id}/performances";
        String body = performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2);
        var result = mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isCreated()).andReturn();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.performanceId")).longValue();
        mockMvc.perform(delete("/api/organizer/performances/{id}", id).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
        entityManager.flush(); entityManager.clear();
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("공개 이력 공연은 비공개라도 진행 중 예약이 있으면 삭제되지 않는다")
    void activeReservationBlocksUnpublishedConcertDeletion() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        var response = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isCreated()).andReturn();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(), "$.performanceId")).longValue();
        mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        mockMvc.perform(post("/api/organizer/concerts/{id}/unpublish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        entityManager.flush();
        jdbc.update("INSERT INTO ticket_reservations (user_id,performance_id,request_key,status,hold_expires_at,created_at) VALUES (?,?,?,'HELD',DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE),UTC_TIMESTAMP(6))", customerId, id, UUID.randomUUID().toString());
        for (String status : java.util.List.of("HELD", "PAYMENT_PENDING", "RECONCILING", "CONFIRMED", "REFUND_PENDING", "REFUND_RECONCILING")) {
            jdbc.update("UPDATE ticket_reservations SET status=? WHERE performance_id=?", status, id);
            mockMvc.perform(delete("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isConflict());
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM concerts WHERE id=?", Boolean.class, concertId)).isTrue();
        }
    }

    @Test
    void deletePerformanceRemovesSeatsBeforeConcertCanBeDeleted() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String body = performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2);
        var result = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isCreated()).andReturn();
        Number id = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.performanceId");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/performances/{id}", id.longValue())
                .with(actor(adminId, "ADMIN"))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats WHERE performance_id=?", Integer.class, id.longValue())).isZero();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", concertId)
                .with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
    }

    @Test
    void auctionReferenceRemainsAfterDeletion() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long auctionConcert = concertWithPeriod(null, null, layoutId, false);
        jdbc.update("INSERT INTO auctions (seller_user_id,performance_id,title,item_name,item_description,starting_price_amount,minimum_increment_amount,access_policy,status,starts_at,base_ends_at,ends_at,extension_duration_seconds,created_at,updated_at) VALUES (?,?,'auction','item','x',1,1,'PUBLIC','SCHEDULED','2027-01-01','2027-01-02','2027-01-02',30,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", ownerId, auctionConcert);
        // 운영처럼 요청마다 별도 트랜잭션에서 FK 위반이 롤백되도록 준비 데이터를 커밋한다.
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        try {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", auctionConcert)
                    .with(actor(adminId, "ADMIN"))).andExpect(status().isNoContent());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE id=? AND deleted_at IS NOT NULL", Integer.class, auctionConcert)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auctions WHERE performance_id=?", Integer.class, auctionConcert)).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM auctions WHERE performance_id=?", auctionConcert);
            jdbc.update("DELETE FROM concerts WHERE id=?", auctionConcert);
        }
    }

    @Test
    @DisplayName("만료된 선점 이력만 있어도, 공개된 공연이어도 회차·공연을 삭제하지 않는다")
    void holdHistoryAndPublicationBlockDeletion() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        var created = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2))).andExpect(status().isCreated()).andReturn();
        long performanceId = ((Number) com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.performanceId")).longValue();
        Long seatId = jdbc.queryForObject("SELECT id FROM performance_seats WHERE performance_id=?", Long.class, performanceId);
        jdbc.update("INSERT INTO ticket_reservations (user_id,performance_id,request_key,status,hold_expires_at,created_at) VALUES (?,?,?,'EXPIRED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", customerId, performanceId, UUID.randomUUID().toString());
        Long reservationId = jdbc.queryForObject("SELECT id FROM ticket_reservations WHERE performance_id=?", Long.class, performanceId);
        jdbc.update("INSERT INTO seat_holds (reservation_id,performance_id,performance_seat_id,price_amount,expires_at,status,created_at,released_at) VALUES (?,?,?,100,UTC_TIMESTAMP(6),'EXPIRED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", reservationId, performanceId, seatId);
        var deletePerformance = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/performances/{id}", performanceId);
        mockMvc.perform(deletePerformance.with(actor(adminId, "ADMIN"))).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats WHERE performance_id=?", Integer.class, performanceId)).isEqualTo(1);
        Long published = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        entityManager.flush();
        jdbc.update("UPDATE concerts SET is_published=TRUE, ever_published=TRUE WHERE id=?", published);
        entityManager.clear();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", published)
                .with(actor(adminId, "ADMIN"))).andExpect(status().isConflict());
        Performance publishedPerformance = Performance.create(published, venueId, layoutId, Instant.parse("2027-03-02T00:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 2, "SCHEDULED");
        entityManager.persist(publishedPerformance);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/performances/{id}", publishedPerformance.getId())
                .with(actor(adminId, "ADMIN"))).andExpect(status().isNoContent());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND deleted_at IS NOT NULL", Integer.class, published)).isEqualTo(1);
    }

    @Test
    void deletedAndExpiredReservationHistoryBlocksPerformanceDeletion() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        Performance performance = Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 2, "SCHEDULED");
        entityManager.persist(performance);
        entityManager.flush();
        jdbc.update("INSERT INTO ticket_reservations (user_id,performance_id,request_key,status,hold_expires_at,created_at) VALUES (?,?,?,'RELEASED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                customerId, performance.getId(), UUID.randomUUID().toString());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/performances/{id}", performance.getId())
                .with(actor(adminId, "ADMIN"))).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ticket_reservations WHERE performance_id=?", Integer.class, performance.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("회차 일괄 등록은 좌석까지 함께 생성하고 겹침이 있으면 전체 취소한다")
    void batchCreatesSeatsAndRollsBackOnOverlap() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String path = "/api/organizer/concerts/{id}/performances/batch";
        String body = "{\"maxTicketsPerUser\":2,\"performances\":["
                + "{\"startsAt\":\"2027-03-01T00:00:00Z\",\"bookingClosesAt\":\"2027-02-25T00:00:00Z\"},"
                + "{\"startsAt\":\"2027-03-01T01:00:00Z\",\"bookingClosesAt\":\"2027-02-25T00:00:00Z\"}]}";
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details.performanceIndex").value(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isZero();
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body.replace("01:00:00Z", "02:00:00Z")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.performances.length()").value(2));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isEqualTo(2);
        jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
        jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
        jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
        jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
    }

    @Test
    void batchRejectsEmptyAndMoreThanTenPerformances() throws Exception {
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3));
        String path = "/api/organizer/concerts/{id}/performances/batch";
        String item = "{\"startsAt\":\"2027-03-01T00:00:00Z\",\"bookingClosesAt\":\"2027-02-25T00:00:00Z\"}";
        String prefix = "{\"maxTicketsPerUser\":2,\"performances\":[";
        for (String body : new String[]{prefix + "]}", prefix + String.join(",", java.util.Collections.nCopies(11, item)) + "]}"}) {
            mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isZero();
    }

    @Test
    @DisplayName("공통 설정된 초안에 회차와 판매 좌석을 등록하고 고객에게는 숨긴다")
    void registersOwnedPerformanceAndChecksRoles() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId, false);
        VenueSection section = VenueSection.create(venueId, "A", "A", "1F", "ACTIVE");
        entityManager.persist(section);
        VenueSeat physicalSeat = VenueSeat.create(venueId, section.getId(), "1", "1", false, "ACTIVE");
        entityManager.persist(physicalSeat);
        entityManager.persist(LayoutSeat.create(new LayoutSeatId(layoutId, physicalSeat.getId()), venueId,
                "A", "1", "1", BigDecimal.ZERO, BigDecimal.ZERO, true));
        entityManager.flush();
        entityManager.persist(ConcertSectionPrice.create(concertId, "A", "VIP", 100L));
        entityManager.flush();
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String body = performanceBody("2027-02-28T15:00:00Z", "2027-02-28T15:00:00Z", 3);
        String path = "/api/organizer/concerts/{id}/performances";
        mockMvc.perform(post(path, concertId).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(path, concertId).with(actor(userId, "USER")).contentType("application/json").content(body)).andExpect(status().isForbidden());
        for (var actor : new RequestPostProcessor[]{actor(otherId, "ORGANIZER")}) {
            mockMvc.perform(post(path, concertId).with(actor).contentType("application/json").content(body)).andExpect(status().isNotFound());
        }
        var result = mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.concertId").value(concertId))
                .andExpect(jsonPath("$.venueId").value(venueId)).andExpect(jsonPath("$.layoutId").value(layoutId))
                .andExpect(jsonPath("$.startsAt").value("2027-02-28T15:00:00Z"))
                .andExpect(jsonPath("$.status").value("SCHEDULED")).andReturn();
        Number performanceId = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.performanceId");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats WHERE performance_id=?", Integer.class, performanceId.longValue())).isEqualTo(1);
        mockMvc.perform(get("/api/concerts/{id}/performances", concertId)).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/performances/{id}/seats", performanceId.longValue()).with(jwt())).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/performances/{id}/seats/status", performanceId.longValue()).with(jwt())).andExpect(status().isNotFound());
        Long saleSeatId = jdbc.queryForObject("SELECT id FROM performance_seats WHERE performance_id=?", Long.class, performanceId.longValue());
        String reservation = "{\"performanceId\":" + performanceId.longValue() + ",\"seatIds\":[" + saleSeatId + "]}";
        mockMvc.perform(post("/api/ticket-reservations").with(actor(customerId, "USER"))
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType("application/json").content(reservation))
                .andExpect(status().isNotFound());
        jdbc.update("DELETE FROM performance_seats WHERE performance_id=?", performanceId.longValue());
        jdbc.update("DELETE FROM performances WHERE id=?", performanceId.longValue());
        jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
        jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
    }

    @Test
    @DisplayName("공연장 시간대의 기간 경계와 예매 시간 순서를 검증한다")
    void validatesPerformanceAndBookingTimes() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        addSellableSeat(layoutId);
        String path = "/api/organizer/concerts/{id}/performances";
        String opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        for (String start : new String[]{"2027-02-28T14:59:59Z", "2027-03-03T15:00:00Z"}) {
            mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                    .content(performanceBody(start, closes, 3))).andExpect(status().isBadRequest());
        }
        for (String body : new String[]{
                performanceBody("2027-03-03T14:59:59Z", opens, 3),
                performanceBody("2027-03-01T00:00:00Z", "2027-03-01T00:00:01Z", 3),
                performanceBody("2027-03-01T00:00:00Z", closes, 0)}) {
            mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-03T14:59:59Z", closes, 3))).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("공연 기간과 같은 공연장의 등록된 배치가 없으면 회차를 생성하지 않는다")
    void requiresConcertPeriodAndVenueLayout() throws Exception {
        Long validLayout = layoutFor(venueId);
        addSellableSeat(validLayout);
        Long missingPeriod = concertWithPeriod(null, null, validLayout);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), validLayout);
        Venue anotherVenue = Venue.create("Other", "Seoul", "Asia/Seoul", "ACTIVE", Instant.now());
        entityManager.persist(anotherVenue);
        Long otherLayout = layoutFor(anotherVenue.getId());
        String path = "/api/organizer/concerts/{id}/performances";
        String starts = "2027-03-01T00:00:00Z", opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        mockMvc.perform(post(path, missingPeriod).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody(starts, closes, 3))).andExpect(status().isBadRequest());
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody(starts, closes, 3))).andExpect(status().isCreated());
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-02T00:00:00Z", closes, 3))).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats ps JOIN performances p ON p.id=ps.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, missingPeriod)).isZero();
    }

    @Test
    @DisplayName("공통 구역 가격은 판매 구역을 모두 채워야 하고 ADMIN도 설정할 수 있다")
    void configuresCommonSectionPrices() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId, false);
        String path = "/api/organizer/concerts/{id}/section-prices";
        String body = "{\"sections\":[{\"sectionLabel\":\"A\",\"grade\":\"VIP\",\"price\":1000}]}";
        mockMvc.perform(put(path, concertId).with(actor(otherId, "ORGANIZER")).contentType("application/json").content(body))
                .andExpect(status().isNotFound());
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.replace("\"A\"", "\"B\""))).andExpect(status().isBadRequest());
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.replace("1000", "0"))).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM concert_section_prices WHERE concert_id=?", Integer.class, concertId)).isZero();
        mockMvc.perform(put(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].sectionLabel").value("A"))
                .andExpect(jsonPath("$[0].price").value(1000));
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.replace("1000", "2000").replace("VIP", "R"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].grade").value("R"));
        assertThat(jdbc.queryForObject("SELECT price FROM concert_section_prices WHERE concert_id=?", Long.class, concertId)).isEqualTo(2000L);
        assertThat(jdbc.queryForObject("SELECT section_label FROM concert_section_prices WHERE concert_id=?", String.class, concertId)).isEqualTo("A");
        mockMvc.perform(get("/api/organizer/concerts/{id}/layouts", concertId).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].sections[0].sectionLabel").value("A"))
                .andExpect(jsonPath("$[0].sections[0].displayName").doesNotExist());
        entityManager.flush();
        jdbc.update("UPDATE concerts SET is_published=TRUE, ever_published=TRUE WHERE id=?", concertId);
        entityManager.clear();
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("주최자는 본인 공연장의 배치와 판매 가능한 구역별 좌석 수를 조회한다")
    void listsOwnVenueLayoutsAndSellableSections() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        VenueSection section = VenueSection.create(venueId, "A", "A 구역", "1F", "ACTIVE");
        entityManager.persist(section);
        for (int number = 1; number <= 2; number++) {
            VenueSeat seat = VenueSeat.create(venueId, section.getId(), "1", String.valueOf(number), false, "ACTIVE");
            entityManager.persist(seat);
            entityManager.persist(LayoutSeat.create(new LayoutSeatId(layoutId, seat.getId()), venueId,
                    number == 1 ? "A" : "B", "1", String.valueOf(number), BigDecimal.ZERO, BigDecimal.ZERO, number == 1));
        }
        entityManager.flush(); entityManager.clear();
        String path = "/api/organizer/concerts/{id}/layouts";
        mockMvc.perform(get(path, concertId)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path, concertId).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].layoutId").value(layoutId))
                .andExpect(jsonPath("$[0].sections.length()").value(1))
                .andExpect(jsonPath("$[0].sections[0].sectionLabel").value("A"))
                .andExpect(jsonPath("$[0].sections[0].sellableSeats").value(1));
    }

    @Test
    @DisplayName("내 공연만 최신순으로 페이지 조회하고 권한과 페이지 범위를 확인한다")
    void listsOnlyOwnConcertsWithPagination() throws Exception {
        Concert older = Concert.create(venueId, ownerId, "이전", "SCHEDULED", Instant.parse("2026-01-01T00:00:00Z"));
        Concert newer = Concert.create(venueId, ownerId, "최근", "SCHEDULED", Instant.parse("2026-02-01T00:00:00Z"));
        entityManager.persist(older); entityManager.persist(newer);
        entityManager.persist(Concert.create(venueId, otherId, "타인", "SCHEDULED", Instant.now()));
        entityManager.flush(); entityManager.clear();
        String path = "/api/organizer/concerts";
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path).with(actor(userId, "USER"))).andExpect(status().isForbidden());
        mockMvc.perform(get(path).with(actor(ownerId, "ORGANIZER")).param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.content[0].concertId").value(newer.getId()));
        mockMvc.perform(get(path).with(actor(ownerId, "ORGANIZER")).param("size", "1").param("page", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].concertId").value(older.getId()));
        mockMvc.perform(get(path).with(actor(adminId, "ADMIN"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3));
        mockMvc.perform(get(path).with(actor(ownerId, "ORGANIZER")).param("size", "101"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("본인 회차의 좌석과 구역 가격 설정 상태를 조회하고 불일치를 구분한다")
    void listsPerformanceSetupAndDetectsInconsistentSeats() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        VenueSection section = VenueSection.create(venueId, "A", "A 구역", "1F", "ACTIVE");
        entityManager.persist(section);
        VenueSeat seat = VenueSeat.create(venueId, section.getId(), "1", "1", false, "ACTIVE");
        entityManager.persist(seat);
        entityManager.persist(LayoutSeat.create(new LayoutSeatId(layoutId, seat.getId()), venueId,
                "A", "1", "1", BigDecimal.ZERO, BigDecimal.ZERO, true));
        VenueSeat second = VenueSeat.create(venueId, section.getId(), "1", "2", false, "ACTIVE");
        entityManager.persist(second);
        entityManager.persist(LayoutSeat.create(new LayoutSeatId(layoutId, second.getId()), venueId,
                "A", "1", "2", BigDecimal.ZERO, BigDecimal.ZERO, true));
        Performance performance = Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 4, "SCHEDULED");
        entityManager.persist(performance); entityManager.flush(); entityManager.clear();
        String path = "/api/organizer/concerts/{id}/performances";
        mockMvc.perform(get(path, concertId)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path, concertId).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(get(path, concertId).with(actor(adminId, "ADMIN"))).andExpect(status().isOk());
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].performance.performanceId").value(performance.getId()))
                .andExpect(jsonPath("$[0].pricingStatus").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$[0].sellableSeatCount").value(2));
        entityManager.persist(TicketSeat.createAvailable(performance.getId(), layoutId, seat.getId(), "VIP", 150000));
        entityManager.flush(); entityManager.clear();
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].pricingStatus").value("INCONSISTENT"));
        entityManager.persist(TicketSeat.createAvailable(performance.getId(), layoutId, second.getId(), "VIP", 120000));
        entityManager.flush(); entityManager.clear();
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].pricingStatus").value("INCONSISTENT"))
                .andExpect(jsonPath("$[0].sections[0].uniform").value(false));
        jdbc.update("UPDATE performance_seats SET price=150000 WHERE performance_id=?", performance.getId());
        entityManager.clear();
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].pricingStatus").value("CONFIGURED"))
                .andExpect(jsonPath("$[0].configuredSeatCount").value(2))
                .andExpect(jsonPath("$[0].sections[0].sectionLabel").value("A"))
                .andExpect(jsonPath("$[0].sections[0].price").value(150000));
        jdbc.update("UPDATE layout_seats SET is_sellable=FALSE WHERE layout_id=? AND venue_seat_id=?", layoutId, seat.getId());
        entityManager.clear();
        mockMvc.perform(get(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].pricingStatus").value("INCONSISTENT"));
    }

    @Test
    @DisplayName("모든 회차 준비 후 관리자가 공개하면 고객이 조회하며 중복 공개는 최초 시각을 유지한다")
    void publishesAllPreparedPerformances() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String path = "/api/organizer/concerts/{id}/performances";
        String opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        for (String start : new String[]{"2027-03-01T00:00:00Z", "2027-03-02T00:00:00Z"}) {
            mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(performanceBody(start, closes, 3)))
                    .andExpect(status().isCreated());
        }
        String publishPath = "/api/organizer/concerts/{id}/publish";
        mockMvc.perform(post(publishPath, concertId)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(publishPath, concertId).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        var result = mockMvc.perform(post(publishPath, concertId).with(actor(adminId, "ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.published").value(true))
                .andExpect(jsonPath("$.publishedAt").exists()).andReturn();
        String publishedAt = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.publishedAt");
        mockMvc.perform(post(publishPath, concertId).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.publishedAt").value(publishedAt));
        mockMvc.perform(get("/api/concerts/{id}", concertId)).andExpect(status().isOk());
        mockMvc.perform(get("/api/concerts/{id}/performances", concertId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    @DisplayName("공개 이력 공연은 비공개와 재공개를 반복하고 회차를 추가한다")
    void unpublishRepublishAndAddPerformance() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String performances = "/api/organizer/concerts/{id}/performances";
        mockMvc.perform(post(performances, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 3)))
                .andExpect(status().isCreated());
        String publish = "/api/organizer/concerts/{id}/publish";
        String unpublish = "/api/organizer/concerts/{id}/unpublish";
        var result = mockMvc.perform(post(publish, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk()).andReturn();
        String publishedAt = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.publishedAt");
        mockMvc.perform(post(unpublish, concertId).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(post(unpublish, concertId).with(actor(userId, "USER"))).andExpect(status().isForbidden());
        mockMvc.perform(post(unpublish, concertId).with(actor(adminId, "ADMIN"))).andExpect(status().isOk()).andExpect(jsonPath("$.published").value(false));
        mockMvc.perform(post(unpublish, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        mockMvc.perform(get("/api/concerts/{id}", concertId)).andExpect(status().isNotFound());
        mockMvc.perform(post(performances, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-02T00:00:00Z", "2027-02-25T00:00:00Z", 3)))
                .andExpect(status().isCreated());
        jdbc.update("UPDATE concerts SET booking_opens_at=NULL WHERE id=?", concertId);
        entityManager.clear();
        mockMvc.perform(post(performances, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-03T00:00:00Z", "2027-02-25T00:00:00Z", 3)))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE performance_seats SET price=price+1 WHERE performance_id IN (SELECT id FROM performances WHERE concert_id=?)", concertId);
        mockMvc.perform(post(publish, concertId).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.publishedAt").value(publishedAt));
        mockMvc.perform(get("/api/concerts/{id}/performances", concertId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    @DisplayName("공개 이력 공연은 마감된 회차를 추가하지 못하고 비공개 전환 후에도 설정이 잠긴다")
    void publishedHistoryKeepsRestrictions() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String performances = "/api/organizer/concerts/{id}/performances";
        var created = mockMvc.perform(post(performances, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 3)))
                .andExpect(status().isCreated()).andReturn();
        Number performanceId = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.performanceId");
        mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        mockMvc.perform(post("/api/organizer/concerts/{id}/unpublish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        mockMvc.perform(put("/api/organizer/performances/{id}", performanceId.longValue()).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 4))).andExpect(status().isBadRequest());

        jdbc.update("UPDATE concerts SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 3 DAY) WHERE id=?", concertId);
        entityManager.clear();
        String closed = Instant.now().minusSeconds(86400).toString();
        mockMvc.perform(post(performances, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-02T00:00:00Z", closed, 3))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("주최 측 회차 취소는 권한과 회차 시작 시각을 검사한다")
    void organizerPerformanceCancellationChecksRoleAndStart() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        Instant now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", java.time.LocalDateTime.class).toInstant(java.time.ZoneOffset.UTC);
        Performance future = Performance.create(concertId, venueId, layoutId, now.plusSeconds(3600), now.minusSeconds(3600), now.plusSeconds(1800), 2, "SCHEDULED");
        Performance started = Performance.create(concertId, venueId, layoutId, now.minusSeconds(1), now.minusSeconds(7200), now.minusSeconds(3600), 2, "SCHEDULED");
        entityManager.persist(future); entityManager.persist(started); entityManager.flush();
        String path = "/api/organizer/performances/{id}/cancel";
        mockMvc.perform(post(path, future.getId())).andExpect(status().isUnauthorized());
        mockMvc.perform(post(path, future.getId()).with(actor(userId, "USER"))).andExpect(status().isForbidden());
        mockMvc.perform(post(path, future.getId()).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(post(path, started.getId()).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
        mockMvc.perform(post(path, future.getId()).with(actor(adminId, "ADMIN"))).andExpect(status().isNoContent());
        mockMvc.perform(post(path, future.getId()).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("비공개 공연과 회차를 주최자가 취소하고 재공개를 거절한다")
    void organizerCancelsUnpublishedConcert() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        var response = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isCreated()).andReturn();
        long performanceId = ((Number) com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(), "$.performanceId")).longValue();
        mockMvc.perform(post("/api/organizer/concerts/{id}/cancel", concertId).with(actor(otherId, "ORGANIZER"))).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/organizer/concerts/{id}/cancel", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
        entityManager.flush(); entityManager.clear();
        assertThat(jdbc.queryForObject("SELECT status FROM performances WHERE id=?", String.class, performanceId)).isEqualTo("CANCELLED");
        mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("공연 공개와 회차 추가가 동시에 요청돼도 공개된 회차는 모두 완전히 준비된다")
    void publicationAndPerformanceCreationSerialize() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String performancePath = "/api/organizer/concerts/{id}/performances";
        String opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        mockMvc.perform(post(performancePath, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", closes, 3)))
                .andExpect(status().isCreated());
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var publication = executor.submit(() -> {
                ready.countDown(); start.await();
                return mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER")))
                        .andReturn().getResponse().getStatus();
            });
            var creation = executor.submit(() -> {
                ready.countDown(); start.await();
                return mockMvc.perform(post(performancePath, concertId).with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(performanceBody("2027-03-02T00:00:00Z", closes, 3)))
                        .andReturn().getResponse().getStatus();
            });
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(publication.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(creation.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(201);
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isEqualTo(count);
            assertThat(jdbc.queryForObject("SELECT is_published FROM concerts WHERE id=?", Boolean.class, concertId)).isTrue();
        } finally {
            start.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    void publicationAndBatchCreationSerializeWithoutPartialSeats() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", closes, 3))).andExpect(status().isCreated());
        String batch = "{\"maxTicketsPerUser\":3,\"performances\":["
                + "{\"startsAt\":\"2027-03-02T00:00:00Z\",\"bookingClosesAt\":\"" + closes + "\"},"
                + "{\"startsAt\":\"2027-03-03T00:00:00Z\",\"bookingClosesAt\":\"" + closes + "\"}]}";
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var publication = executor.submit(() -> { ready.countDown(); start.await();
                return mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER"))).andReturn().getResponse().getStatus(); });
            var creation = executor.submit(() -> { ready.countDown(); start.await();
                return mockMvc.perform(post("/api/organizer/concerts/{id}/performances/batch", concertId).with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(batch)).andReturn().getResponse().getStatus(); });
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(publication.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
            int status = creation.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(status).isIn(201, 400);
            int expected = status == 201 ? 3 : 1;
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isEqualTo(expected);
        } finally {
            start.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    @DisplayName("같은 시작 시각의 단건 회차 등록이 동시에 요청돼도 하나만 생성된다")
    void concurrentSingleCreationsCannotOverlap() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        String body = performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2);
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> create = () -> { ready.countDown(); start.await();
                return mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(body)).andReturn().getResponse().getStatus(); };
            var first = executor.submit(create);
            var second = executor.submit(create);
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.List.of(first.get(20, java.util.concurrent.TimeUnit.SECONDS), second.get(20, java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 400);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isEqualTo(1);
        } finally {
            start.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    @DisplayName("공개된 공연의 회차 수정은 진행 중인 선점을 기다리지 않고 거절된다")
    void publishedPerformanceUpdateDoesNotWaitForHolds() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        Performance performance = Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse("2027-02-20T00:00:00Z"), Instant.parse("2027-02-25T00:00:00Z"), 2, "SCHEDULED");
        entityManager.persist(performance);
        entityManager.flush();
        jdbc.update("UPDATE concerts SET is_published=TRUE, ever_published=TRUE WHERE id=?", concertId);
        Long performanceId = performance.getId();
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        var locked = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            // 선점 트랜잭션처럼 회차 행에 공유 잠금을 잡고 있는다.
            var hold = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        jdbc.queryForObject("SELECT id FROM performances WHERE id=? FOR SHARE", Long.class, performanceId);
                        locked.countDown();
                        try { release.await(20, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }));
            assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String body = performanceBody("2027-03-02T00:00:00Z", "2027-02-25T00:00:00Z", 2);
            var update = executor.submit(() -> mockMvc.perform(put("/api/organizer/performances/{id}", performanceId)
                    .with(actor(ownerId, "ORGANIZER")).contentType("application/json").content(body)).andReturn().getResponse().getStatus());
            assertThat(update.get(3, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(400);
            release.countDown();
            hold.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            release.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    @DisplayName("회차가 먼저 등록된 초안 공연도 회차와 함께 삭제된다")
    void deletionAfterPerformanceCreationDeletesBoth() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        var created = mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isCreated()).andReturn();
        long performanceId = ((Number) com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.performanceId")).longValue();
        mockMvc.perform(delete("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER")))
                .andExpect(status().isNoContent());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM performances WHERE id=?", Boolean.class, performanceId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats WHERE performance_id=?", Integer.class, performanceId)).isZero();
    }

    @Test
    @DisplayName("공연 삭제가 먼저 완료되면 새 회차를 등록할 수 없다")
    void performanceCreationAfterDeletionIsRejected() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        mockMvc.perform(delete("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isNoContent());
        entityManager.flush(); entityManager.clear();
        mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "등록 선행={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("공연 삭제와 회차 등록은 잠금 순서에 따라 원자적으로 직렬화된다")
    void orderedDeletionAndCreation(boolean creationFirst) throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        var firstDone = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var firstConnectionId = new java.util.concurrent.atomic.AtomicLong();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.Callable<Integer> create = () -> mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId)
                .with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2))).andReturn().getResponse().getStatus();
        java.util.concurrent.Callable<Integer> remove = () -> mockMvc.perform(delete("/api/organizer/concerts/{id}", concertId)
                .with(actor(ownerId, "ORGANIZER"))).andReturn().getResponse().getStatus();
        try {
            var first = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                try {
                    firstConnectionId.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                    int result = (creationFirst ? create : remove).call();
                    firstDone.countDown();
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("선행 트랜잭션 대기 초과");
                    return result;
                } catch (Exception ex) { throw new IllegalStateException(ex); }
            }));
            assertThat(firstDone.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var secondStarted = new java.util.concurrent.CountDownLatch(1);
            var second = executor.submit(() -> { secondStarted.countDown(); return (creationFirst ? remove : create).call(); });
            assertThat(secondStarted.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            try (var root = java.sql.DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
                 var statement = root.prepareStatement("""
                         SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                         JOIN performance_schema.data_locks blocking ON blocking.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
                         JOIN performance_schema.threads holder ON holder.THREAD_ID = blocking.THREAD_ID
                         WHERE blocking.OBJECT_SCHEMA = DATABASE() AND blocking.OBJECT_NAME = 'concerts'
                           AND holder.PROCESSLIST_ID = ?
                         """)) {
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() -> {
                    statement.setLong(1, firstConnectionId.get());
                    try (var rows = statement.executeQuery()) { return rows.next() && rows.getInt(1) > 0; }
                });
            }
            release.countDown();
            assertThat(first.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(creationFirst ? 201 : 204);
            assertThat(second.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(creationFirst ? 204 : 404);
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM concerts WHERE id=?", Boolean.class, concertId)).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND deleted_at IS NULL", Integer.class, concertId)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND deleted_at IS NOT NULL", Integer.class, concertId)).isEqualTo(creationFirst ? 1 : 0);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isZero();
        } finally {
            release.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    void deletionAndPerformanceCreationSerialize() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var deletion = executor.submit(() -> { ready.countDown(); start.await();
                return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/organizer/concerts/{id}", concertId)
                        .with(actor(ownerId, "ORGANIZER"))).andReturn().getResponse().getStatus(); });
            var creation = executor.submit(() -> { ready.countDown(); start.await();
                return mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                        .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                        .andReturn().getResponse().getStatus(); });
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int deleted = deletion.get(20, java.util.concurrent.TimeUnit.SECONDS);
            int created = creation.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(deleted).as("공연 삭제 응답 (회차 등록 응답=%s)", created).isEqualTo(204);
            assertThat(created).as("회차 등록 응답 (공연 삭제 응답=%s)", deleted).isIn(201, 404);
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM concerts WHERE id=?", Boolean.class, concertId)).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND deleted_at IS NULL", Integer.class, concertId)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND deleted_at IS NOT NULL", Integer.class, concertId)).isEqualTo(created == 201 ? 1 : 0);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", Integer.class, concertId)).isZero();
        } finally {
            start.countDown(); executor.shutdownNow();
            assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE s FROM performance_seats s JOIN performances p ON p.id=s.performance_id WHERE p.concert_id=?", concertId);
            jdbc.update("DELETE FROM performances WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
            jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
        }
    }

    @Test
    @DisplayName("공연 예매 오픈이 지났거나, 회차 예매 오픈이 공연 값과 다르거나, 좌석 가격이 불일치하면 전체 공개되지 않는다")
    void rejectsIncompletePublication() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String path = "/api/organizer/concerts/{id}/publish";
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
        String performancePath = "/api/organizer/concerts/{id}/performances";
        for (String start : new String[]{"2027-03-01T00:00:00Z", "2027-03-02T00:00:00Z"}) {
            mockMvc.perform(post(performancePath, concertId).with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(performanceBody(start, "2027-02-25T00:00:00Z", 3)))
                    .andExpect(status().isCreated());
        }
        entityManager.flush(); entityManager.clear();
        jdbc.update("UPDATE concerts SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE id=?", concertId);
        jdbc.update("UPDATE performances p JOIN concerts c ON c.id=p.concert_id SET p.booking_opens_at=c.booking_opens_at WHERE c.id=?", concertId);
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
        entityManager.clear();
        jdbc.update("UPDATE concerts SET booking_opens_at='2027-02-20 00:00:00' WHERE id=?", concertId);
        jdbc.update("UPDATE performances SET booking_opens_at='2027-02-21 00:00:00' WHERE concert_id=? ORDER BY id DESC LIMIT 1", concertId);
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
        entityManager.clear();
        jdbc.update("UPDATE performances SET booking_opens_at='2027-02-20 00:00:00' WHERE concert_id=?", concertId);
        jdbc.update("UPDATE performance_seats SET price=101 WHERE performance_id=(SELECT MAX(id) FROM performances WHERE concert_id=?)", concertId);
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT is_published FROM concerts WHERE id=?", Boolean.class, concertId)).isFalse();
        mockMvc.perform(get("/api/concerts/{id}", concertId)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("관리자가 공통 가격을 바꾸고 회차 간 겹침을 차단하며 맞닿는 회차는 허용한다")
    void adminSetsPricesAndPerformanceOverlapIsRejected() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId, false);
        String prices = "{\"sections\":[{\"sectionLabel\":\"A\",\"grade\":\"VIP\",\"price\":100}]}";
        String pricePath = "/api/organizer/concerts/{id}/section-prices";
        mockMvc.perform(put(pricePath, concertId).with(actor(otherId, "ORGANIZER"))
                .contentType("application/json").content(prices)).andExpect(status().isNotFound());
        mockMvc.perform(put(pricePath, concertId).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(prices.replace("100", "0"))).andExpect(status().isBadRequest());
        mockMvc.perform(put(pricePath, concertId).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(prices)).andExpect(status().isOk());
        mockMvc.perform(put(pricePath, concertId).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(prices.replace("100", "200"))).andExpect(status().isOk());
        String path = "/api/organizer/concerts/{id}/performances";
        String opens = "2027-02-20T00:00:00Z", closes = "2027-02-25T00:00:00Z";
        mockMvc.perform(post(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json")
                .content(performanceBody("2027-03-01T00:00:00Z", closes, 2))).andExpect(status().isCreated());
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-01T01:59:59Z", closes, 2))).andExpect(status().isBadRequest());
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-01T02:00:00Z", closes, 2))).andExpect(status().isCreated());
        mockMvc.perform(put(pricePath, concertId).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(prices)).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats ps JOIN performances p ON p.id=ps.performance_id WHERE p.concert_id=? AND ps.price=200", Integer.class, concertId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performance_seats ps JOIN performances p ON p.id=ps.performance_id WHERE p.concert_id=? AND ps.grade='VIP'", Integer.class, concertId)).isEqualTo(2);
    }

    @Test
    @DisplayName("판매 구역 설정이 일치하지 않으면 회차와 좌석을 남기지 않는다")
    void rollsBackPerformanceWhenSeatPreparationFails() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();
        mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=?", Integer.class, concertId)).isZero();
        jdbc.update("DELETE FROM concert_section_prices WHERE concert_id=?", concertId);
        jdbc.update("DELETE FROM concerts WHERE id=?", concertId);
    }

    @Test
    @DisplayName("공개된 공연은 관리자도 일정과 회차를 변경할 수 없지만 제목은 수정할 수 있다")
    void publishedConcertOnlyAllowsTitleAndDescriptionChanges() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        Concert concert = entityManager.find(Concert.class, concertId);
        concert.publish(Instant.now());
        entityManager.flush();
        String path = "/api/organizer/concerts/{id}";
        String body = "{\"title\":\"새 제목\",\"periodStartDate\":\"2027-03-01\",\"periodEndDate\":\"2027-03-03\",\"durationMinutes\":120}";
        mockMvc.perform(put(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json").content(body))
                .andExpect(status().isOk());
        mockMvc.perform(put(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json")
                .content(body.replace("120", "90"))).andExpect(status().isBadRequest());
        mockMvc.perform(post(path + "/performances", concertId).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("회차 등록 순서와 무관하게 시작 시각 순으로 소요 시간 겹침을 검사한다")
    void durationChangesUseStartTimeOrder() throws Exception {
        Long layoutId = layoutFor(venueId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        entityManager.persist(Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T03:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 2, "SCHEDULED"));
        entityManager.persist(Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse("2027-02-01T00:00:00Z"), Instant.parse("2027-02-28T00:00:00Z"), 2, "SCHEDULED"));
        entityManager.flush();
        String body = "{\"title\":\"공연\",\"periodStartDate\":\"2027-03-01\",\"periodEndDate\":\"2027-03-03\",\"durationMinutes\":180}";
        mockMvc.perform(put("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isOk());
        mockMvc.perform(put("/api/organizer/concerts/{id}", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body.replace("180", "181"))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("공연과 회차 수정은 본인 권한과 기간·예매 시각을 검증한다")
    void updatesConcertAndPerformanceWithScheduleLimits() throws Exception {
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3));
        Long layoutId = layoutFor(venueId);
        Performance performance = Performance.create(concertId, venueId, layoutId, Instant.parse("2027-03-01T00:00:00Z"),
                Instant.parse(OPENS), Instant.parse("2027-02-28T00:00:00Z"), 4, "SCHEDULED");
        entityManager.persist(performance); entityManager.flush(); entityManager.clear();
        String concertPath = "/api/organizer/concerts/{id}";
        String concertBody = "{\"title\":\"변경\",\"description\":\"소개\",\"periodStartDate\":\"2027-03-01\",\"periodEndDate\":\"2027-03-04\",\"durationMinutes\":120}";
        mockMvc.perform(put(concertPath, concertId).with(actor(otherId, "ORGANIZER"))
                .contentType("application/json").content(concertBody)).andExpect(status().isNotFound());
        mockMvc.perform(put(concertPath, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(concertBody)).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("변경")).andExpect(jsonPath("$.durationMinutes").value(120));
        String path = "/api/organizer/performances/{id}";
        String body = performanceBody("2027-03-02T00:00:00Z", "2027-03-01T00:00:00Z", 2);
        mockMvc.perform(put(path, performance.getId()).with(actor(adminId, "ADMIN"))
                .contentType("application/json").content(body)).andExpect(status().isOk());
        mockMvc.perform(put(path, performance.getId()).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.maxTicketsPerUser").value(2)).andExpect(jsonPath("$.startsAt").value("2027-03-02T00:00:00Z"));
        String excluded = "{\"title\":\"잘못된 기간\",\"periodStartDate\":\"2027-03-03\",\"periodEndDate\":\"2027-03-04\"}";
        mockMvc.perform(put(concertPath, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(excluded)).andExpect(status().isBadRequest());
        entityManager.flush(); entityManager.clear();
        jdbc.update("UPDATE concerts SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 HOUR) WHERE id=?", concertId);
        jdbc.update("UPDATE performances SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 HOUR) WHERE id=?", performance.getId());
        String raised = body.replace("\"maxTicketsPerUser\":2", "\"maxTicketsPerUser\":3");
        mockMvc.perform(put(path, performance.getId()).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(raised)).andExpect(status().isConflict());
        // 거래 이력이 없는 초안은 공연 예매 오픈을 미래로 바꿔 다시 준비한다.
        mockMvc.perform(put(concertPath + "/booking-opens-at", concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content("{\"bookingOpensAt\":\"2027-02-21T00:00:00Z\"}")).andExpect(status().isOk());
        mockMvc.perform(put(path, performance.getId()).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(raised)).andExpect(status().isOk())
                .andExpect(jsonPath("$.bookingOpensAt").value("2027-02-21T00:00:00Z"));
        entityManager.flush(); entityManager.clear();
        jdbc.update("UPDATE performances SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 HOUR) WHERE id=?", performance.getId());
        mockMvc.perform(put(concertPath, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(concertBody.replace("\"durationMinutes\":120", "\"durationMinutes\":90")))
                .andExpect(status().isConflict());
        mockMvc.perform(put(concertPath, concertId).with(actor(ownerId, "ORGANIZER"))
                .contentType("application/json").content(concertBody.replace("변경", "오픈 후 소개 수정")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("오픈 후 소개 수정"));
    }

    @Test
    @DisplayName("회차 예매 마감을 비우면 전날 17시(공연장 시간대)이고, 공연 예매 오픈이 없거나 기본 마감보다 늦으면 등록하지 않는다")
    void defaultsBookingCloseAndRequiresConcertOpens() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        String path = "/api/organizer/concerts/{id}/performances";
        // 2027-03-01T03:00Z는 서울 3월 1일 12시다. 기본 마감은 2월 28일 17시(서울) = 08:00Z.
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                        .content("{\"startsAt\":\"2027-03-01T03:00:00Z\",\"maxTicketsPerUser\":2}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.bookingOpensAt").value(OPENS))
                .andExpect(jsonPath("$.bookingClosesAt").value("2027-02-28T08:00:00Z"));
        mockMvc.perform(post(path + "/batch", concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                        .content("{\"maxTicketsPerUser\":2,\"performances\":[{\"startsAt\":\"2027-03-02T03:00:00Z\"}]}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.performances[0].bookingOpensAt").value(OPENS))
                .andExpect(jsonPath("$.performances[0].bookingClosesAt").value("2027-03-01T08:00:00Z"));
        entityManager.flush(); entityManager.clear();
        jdbc.update("UPDATE concerts SET booking_opens_at='2027-03-02 08:00:00' WHERE id=?", concertId);
        mockMvc.perform(post(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content("{\"startsAt\":\"2027-03-03T03:00:00Z\",\"maxTicketsPerUser\":2}")).andExpect(status().isBadRequest());
        Concert withoutOpens = Concert.createDraft(venueId, ownerId, "공연", "SCHEDULED", Instant.now(), null,
                LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), 120, layoutId, null);
        entityManager.persist(withoutOpens);
        entityManager.persist(ConcertSectionPrice.create(withoutOpens.getId(), "A", "R", 100L));
        entityManager.flush();
        mockMvc.perform(post(path, withoutOpens.getId()).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(performanceBody("2027-03-01T00:00:00Z", "2027-02-25T00:00:00Z", 2))).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id IN (?, ?)", Integer.class, concertId, withoutOpens.getId()))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("공연 예매 오픈 변경은 모든 회차에 반영하고, 첫 공개 뒤에는 오픈 전일 때 미래 시각으로만 바꾼다")
    void bookingOpensChangeAppliesToAllPerformances() throws Exception {
        Long layoutId = layoutFor(venueId);
        addSellableSeat(layoutId);
        Long concertId = concertWithPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3), layoutId);
        for (String start : new String[]{"2027-03-01T00:00:00Z", "2027-03-02T00:00:00Z"}) {
            mockMvc.perform(post("/api/organizer/concerts/{id}/performances", concertId).with(actor(ownerId, "ORGANIZER"))
                    .contentType("application/json").content(performanceBody(start, "2027-02-25T00:00:00Z", 3))).andExpect(status().isCreated());
        }
        String path = "/api/organizer/concerts/{id}/booking-opens-at";
        String body = "{\"bookingOpensAt\":\"%s\"}";
        mockMvc.perform(put(path, concertId).with(actor(otherId, "ORGANIZER")).contentType("application/json")
                .content(body.formatted("2027-02-22T00:00:00Z"))).andExpect(status().isNotFound());
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.formatted("2027-02-25T00:00:00Z"))).andExpect(status().isBadRequest());
        mockMvc.perform(put(path, concertId).with(actor(adminId, "ADMIN")).contentType("application/json")
                .content(body.formatted("2027-02-22T00:00:00Z"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.bookingOpensAt").value("2027-02-22T00:00:00Z"));
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND booking_opens_at='2027-02-22 00:00:00'",
                Integer.class, concertId)).isEqualTo(2);
        mockMvc.perform(post("/api/organizer/concerts/{id}/publish", concertId).with(actor(ownerId, "ORGANIZER"))).andExpect(status().isOk());
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.formatted("2027-02-23T00:00:00Z"))).andExpect(status().isOk());
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.formatted("2020-01-01T00:00:00Z"))).andExpect(status().isConflict());
        entityManager.flush(); entityManager.clear();
        jdbc.update("UPDATE concerts SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 HOUR) WHERE id=?", concertId);
        jdbc.update("UPDATE performances SET booking_opens_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 HOUR) WHERE concert_id=?", concertId);
        mockMvc.perform(put(path, concertId).with(actor(ownerId, "ORGANIZER")).contentType("application/json")
                .content(body.formatted("2027-02-24T00:00:00Z"))).andExpect(status().isConflict());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM performances WHERE concert_id=? AND booking_opens_at='2027-02-24 00:00:00'",
                Integer.class, concertId)).isZero();
    }
}
