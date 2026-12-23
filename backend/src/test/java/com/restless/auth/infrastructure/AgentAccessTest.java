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

/** 에이전트 토큰은 드롭 대기열과 재고 점유만 쓴다. 결제, 환불, 점유 취소는 회원이 직접 한다. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AgentAccessTest {

    private static final long MEMBER_ID = 1L;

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
    })
    void 에이전트는_결제_환불_점유_취소를_할_수_없다(String method, String path) throws Exception {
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
                    if (statusOf(as(agentToken(), request(method.asHttpMethod(), path))) != 403) {
                        open.add(method + " " + pattern);
                    }
                }
            }
        }

        assertThat(checked).isGreaterThan(4);
        assertThat(open).containsExactlyInAnyOrder(
                "POST /api/drops/{dropId}/queue/entries",
                "GET /api/drops/{dropId}/queue/me",
                "POST /api/drops/{dropId}/reservations",
                "GET /api/drops/{dropId}/reservations/{reservationId}");
    }

    @Test
    void 에이전트의_점유_요청은_접근_규칙을_지나_드롭을_찾는다() throws Exception {
        mockMvc.perform(as(agentToken(), post("/api/drops/999999/reservations"))
                        .header("Idempotency-Key", "agent-access-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"variantId":1,"recipient":"회원","phone":"010-0000-0000","address":"서울"}"""))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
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
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofMinutes(30)), ZoneOffset.UTC);
        String expired = new JwtTokenProvider(jwtProperties, past).issueForAgent(MEMBER_ID).value();

        mockMvc.perform(as(expired, get("/api/drops/1/queue/me"))).andExpect(status().isUnauthorized());
    }

    private String agentToken() {
        return tokenProvider.issueForAgent(MEMBER_ID).value();
    }

    private int statusOf(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
}
