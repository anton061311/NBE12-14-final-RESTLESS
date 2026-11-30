package com.restless.ticketing;

import static org.mockito.Mockito.when;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
        @MockitoBean ConcertQueryService concerts;

        @DynamicPropertySource
        static void redis(DynamicPropertyRegistry registry) {
            registry.add("restless.ticketing.queue.redis.url", TicketQueueRedisContainer::url);
        }

        @Test
        @DisplayName("로그인 회원은 진입해 바로 입장권을 받거나 대기표를 받고, 대기표 헤더로 순번을 조회한다")
        void enterAndPoll() throws Exception {
            long performance = System.nanoTime() % 1_000_000 + 1_000; // 다른 테스트와 Redis 키가 겹치지 않게
            when(concerts.findPublishedBookingPerformance(performance)).thenReturn(Optional.of(
                    new BookingPerformance(1L, Instant.now().minusSeconds(1), Instant.now().plus(Duration.ofDays(1)), 4)));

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
    }
}
