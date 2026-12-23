package com.restless.auth.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.TestcontainersConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 에이전트 토큰은 드롭 대기열과 재고 점유만 쓴다. 결제, 환불, 점유 취소, 위임은 회원이 직접 한다. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AgentAccessTest {

    private static final long MEMBER_ID = 1L;
    private static final long NO_DELEGATION = 999_999L;

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider tokenProvider;
    @Autowired JwtProperties jwtProperties;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @ParameterizedTest
    @CsvSource({
            "POST, /api/payments",
            "POST, /api/payments/confirm",
            "POST, /api/payments/15/refunds",
            "POST, /api/drops/1/reservations/1/cancel",
            "POST, /api/drops/1/reservations",
            "POST, /api/me/drop-delegations",
    })
    void 에이전트는_결제_환불_점유_취소와_위임_생성을_할_수_없다(String method, String path) throws Exception {
        mockMvc.perform(as(agentToken(), request(HttpMethod.valueOf(method), path)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    /** 새 API가 생겨도 허용 목록에 넣기 전에는 에이전트에게 열리지 않는다. */
    @Test
    void 로그인이_필요한_API_중_에이전트에게_열린_것은_네_개뿐이다() throws Exception {
        Set<String> open = new TreeSet<>();
        int checked = 0;
        for (var info : mappings.getHandlerMethods().keySet()) {
            for (var method : info.getMethodsCondition().getMethods()) {
                for (String pattern : info.getPatternValues()) {
                    if (List.of(SecurityConfig.AUTH_PUBLIC_POST_PATHS).contains(pattern)) continue;
                    String path = pattern.replaceAll("\\{[^}]+}", "1");
                    if (statusOf(request(method.asHttpMethod(), path)) != 401) continue; // 공개 API
                    checked++;
                    var response = mockMvc.perform(as(agentToken(), request(method.asHttpMethod(), path)))
                            .andReturn().getResponse();
                    // 접근 규칙을 지난 뒤 위임이 없어 거절된 403은 코드가 다르다.
                    boolean blocked = response.getStatus() == 403
                            && response.getContentAsString().contains("\"code\":\"FORBIDDEN\"");
                    if (!blocked) open.add(method + " " + pattern);
                }
            }
        }

        assertThat(checked).isGreaterThan(4);
        assertThat(open).containsExactlyInAnyOrder(
                "POST /api/drops/{dropId}/queue/entries",
                "GET /api/drops/{dropId}/queue/me",
                "POST /api/drops/{dropId}/reservations/agent",
                "GET /api/drops/{dropId}/reservations/{reservationId}");
    }

    @Test
    void 위임_기록이_없는_토큰은_접근_규칙을_지나도_점유하지_못한다() throws Exception {
        mockMvc.perform(as(agentToken(), post("/api/drops/1/reservations/agent")).header("Idempotency-Key", "k"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_DELEGATION_INACTIVE"));
    }

    @Test
    void 회원은_에이전트용_점유_API를_쓸_수_없다() throws Exception {
        String member = tokenProvider.issue(MEMBER_ID, "USER").value();

        mockMvc.perform(as(member, post("/api/drops/1/reservations/agent")).header("Idempotency-Key", "k"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void 회원_본인의_환불_요청은_접근_규칙을_지나간다() throws Exception {
        int status = statusOf(as(tokenProvider.issue(MEMBER_ID, "USER").value(), post("/api/payments/999999/refunds"))
                .header("Idempotency-Key", "agent-access-test")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"단순 변심\"}"));

        assertThat(status).isEqualTo(404);
    }

    @Test
    void 만료된_에이전트_토큰이면_403이_아니라_401() throws Exception {
        Instant past = Instant.now().minus(Duration.ofMinutes(30));
        String expired = new JwtTokenProvider(jwtProperties, Clock.fixed(past, ZoneOffset.UTC))
                .issueForAgent(MEMBER_ID, NO_DELEGATION, past.plusSeconds(60));

        mockMvc.perform(as(expired, get("/api/drops/1/queue/me"))).andExpect(status().isUnauthorized());
    }

    private String agentToken() {
        return tokenProvider.issueForAgent(MEMBER_ID, NO_DELEGATION, Instant.now().plusSeconds(600));
    }

    private int statusOf(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
}
