package com.restless.ticketing;

import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.TestcontainersConfiguration;
import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.BookingPerformance;
import com.restless.ticketing.infrastructure.TicketQueueRedisContainer;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@DisplayName("티켓팅 대기열 API (ADR-0010)")
class TicketQueueApiTest {
    private static final String ENTER = "/api/performances/{performanceId}/queue";
    private static final String STATUS = "/api/performances/{performanceId}/queue/status";

    @Nested
    @DisplayName("대기열을 켜면")
    @SpringBootTest(properties = {
            "spring.docker.compose.enabled=false",
            "restless.ticketing.queue.enabled=true",
            "restless.ticketing.queue.signing-key=api-test-signing-key-api-test-signing-key",
            "restless.ticketing.queue.admit-rate-per-second=1",
            "restless.ticketing.queue.burst-seconds=1"
    })
    @AutoConfigureMockMvc
    @Import(TestcontainersConfiguration.class)
    class Enabled {
        @Autowired MockMvc mockMvc;
        // 실제 조회는 그대로 두고, 대기열이 보는 회차 정보만 정한다. 좌석 API는 없는 회차라 입장권을 통과하면 404다.
        @MockitoSpyBean ConcertQueryService concerts;

        @DynamicPropertySource
        static void redis(DynamicPropertyRegistry registry) {
            registry.add("restless.ticketing.queue.redis.url", TicketQueueRedisContainer::url);
        }

        @Test
        @DisplayName("로그인 회원은 진입해 바로 입장권을 받거나 대기표를 받고, 대기표 헤더로 순번을 조회한다")
        void enterAndPoll() throws Exception {
            long performance = System.nanoTime() % 1_000_000 + 1_000; // 다른 테스트와 Redis 키가 겹치지 않게
            openBooking(performance);

            mockMvc.perform(post(ENTER, performance).with(jwt().jwt(t -> t.subject("1"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ADMITTED"))
                    .andExpect(jsonPath("$.pass").isString())
                    .andExpect(jsonPath("$.passExpiresAt").isString());

            String body = mockMvc.perform(post(ENTER, performance).with(jwt().jwt(t -> t.subject("2"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("WAITING"))
                    .andExpect(jsonPath("$.number").value(2))
                    .andExpect(jsonPath("$.ahead").value(1))
                    .andExpect(jsonPath("$.pollAfterMs").value(1000))
                    .andReturn().getResponse().getContentAsString();
            String ticket = com.jayway.jsonpath.JsonPath.read(body, "$.ticket");

            mockMvc.perform(get(STATUS, performance).header("Queue-Ticket", ticket).with(jwt().jwt(t -> t.subject("2"))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.number").value(2));
            mockMvc.perform(get(STATUS, performance).header("Queue-Ticket", ticket).with(jwt().jwt(t -> t.subject("3"))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TICKET_QUEUE_TICKET_INVALID"));
            mockMvc.perform(post(ENTER, performance)).andExpect(status().isUnauthorized());
        }

        private void openBooking(long performance) {
            doReturn(Optional.of(new BookingPerformance(1L, Instant.now().minusSeconds(1), Instant.now().plus(Duration.ofDays(1)), 4)))
                    .when(concerts).findPublishedBookingPerformance(performance);
        }

        private String passFor(long performance, String user) throws Exception {
            String body = mockMvc.perform(post(ENTER, performance).with(jwt().jwt(t -> t.subject(user))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ADMITTED"))
                    .andReturn().getResponse().getContentAsString();
            return com.jayway.jsonpath.JsonPath.read(body, "$.pass");
        }

        @Test
        @DisplayName("예매 기간에는 좌석 조회 3개와 새 선점에 그 사용자·회차의 입장권이 있어야 하고, 없으면 403이다")
        void seatApisAndHoldRequirePass() throws Exception {
            long performance = System.nanoTime() % 1_000_000 + 2_000_000;
            long other = performance + 1;
            openBooking(performance);
            openBooking(other);
            String pass = passFor(performance, "11");
            String otherPerformancePass = passFor(other, "11");
            // 이 컨텍스트는 회차마다 1명만 바로 입장하므로 남의 입장권·만료된 입장권은 같은 키로 직접 서명한다.
            var tokens = new com.restless.ticketing.application.queue.TicketQueueTokens("api-test-signing-key-api-test-signing-key");
            String otherUserPass = tokens.sign(new com.restless.ticketing.application.queue.TicketQueueTokens.Pass(12, performance, System.currentTimeMillis() + 600_000));
            String expiredPass = tokens.sign(new com.restless.ticketing.application.queue.TicketQueueTokens.Pass(11, performance, System.currentTimeMillis() - 1));
            String hold = "{\"performanceId\":" + performance + ",\"seatIds\":[1]}";

            for (String path : new String[] {"/api/performances/{id}/seats", "/api/performances/{id}/seats/status",
                    "/api/performances/{id}/booking-availability"}) {
                mockMvc.perform(get(path, performance).with(jwt().jwt(t -> t.subject("11"))))
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TICKET_QUEUE_ADMISSION_REQUIRED"));
                for (String wrong : new String[] {otherPerformancePass, otherUserPass, expiredPass, pass + "x"}) {
                    mockMvc.perform(get(path, performance).header("Queue-Pass", wrong).with(jwt().jwt(t -> t.subject("11"))))
                            .andExpect(status().isForbidden());
                }
                // 입장권을 통과하면 원래 처리로 간다. 테스트 회차는 DB에 없어 404다.
                mockMvc.perform(get(path, performance).header("Queue-Pass", pass).with(jwt().jwt(t -> t.subject("11"))))
                        .andExpect(status().isNotFound());
            }
            mockMvc.perform(post("/api/ticket-reservations").header("Idempotency-Key", "k1").contentType("application/json").content(hold)
                            .with(jwt().jwt(t -> t.subject("11"))))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TICKET_QUEUE_ADMISSION_REQUIRED"));
            mockMvc.perform(post("/api/ticket-reservations").header("Idempotency-Key", "k2").header("Queue-Pass", pass)
                            .contentType("application/json").content(hold).with(jwt().jwt(t -> t.subject("11"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("예매 시작 전에는 입장권 없이 좌석 조회가 원래 처리로 간다")
        void noPassNeededBeforeBookingOpens() throws Exception {
            long performance = System.nanoTime() % 1_000_000 + 3_000_000;
            doReturn(Optional.of(new BookingPerformance(1L, Instant.now().plusSeconds(3600), Instant.now().plus(Duration.ofDays(1)), 4)))
                    .when(concerts).findPublishedBookingPerformance(performance);
            mockMvc.perform(get("/api/performances/{id}/seats", performance).with(jwt().jwt(t -> t.subject("11"))))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    @DisplayName("대기열이 꺼져 있으면(기본값)")
    @SpringBootTest(properties = "spring.docker.compose.enabled=false")
    @AutoConfigureMockMvc
    @Import(TestcontainersConfiguration.class)
    class Disabled {
        @Autowired MockMvc mockMvc;

        @Test
        @DisplayName("대기열 API가 없다")
        void queueApiIsAbsent() throws Exception {
            mockMvc.perform(post(ENTER, 1L).with(jwt().jwt(t -> t.subject("1")))).andExpect(status().isNotFound());
            mockMvc.perform(get(STATUS, 1L).header("Queue-Ticket", "x").with(jwt().jwt(t -> t.subject("1"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("좌석 조회와 선점은 입장권을 보지 않는다")
        void seatApisDoNotCheckPass() throws Exception {
            mockMvc.perform(get("/api/performances/{id}/seats", 987_654_321L).with(jwt().jwt(t -> t.subject("1"))))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/api/ticket-reservations").header("Idempotency-Key", "k").contentType("application/json")
                            .content("{\"performanceId\":987654321,\"seatIds\":[1]}").with(jwt().jwt(t -> t.subject("1"))))
                    .andExpect(status().isNotFound());
        }
    }
}
