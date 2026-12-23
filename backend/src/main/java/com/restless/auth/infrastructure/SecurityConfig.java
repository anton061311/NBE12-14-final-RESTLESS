package com.restless.auth.infrastructure;

import java.time.Clock;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthenticatedAuthorizationManager;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationManagers;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/**
 * 인증 규칙.
 *
 * <ul>
 *   <li>기본: 모든 요청은 로그인 필요.</li>
 *   <li>에이전트: 드롭 대기열과 재고 점유만. 결제와 환불은 회원이 직접 한다.</li>
 *   <li>공개: 가입, 로그인, health, 아래 {@link #PUBLIC_GET_PATHS}의 조회.</li>
 *   <li>{@code /api/admin/**}: ADMIN만.</li>
 *   <li>탈퇴한 회원의 쓰기 요청: 거절 ({@link WithdrawnMemberSecurityConfig}).</li>
 * </ul>
 *
 * <p>로그인 없이 볼 조회 API를 만들면 {@link #PUBLIC_GET_PATHS}에 추가한다.
 */
@Configuration
@EnableConfigurationProperties({JwtProperties.class, RefreshTokenProperties.class})
public class SecurityConfig implements WebMvcConfigurer {

    /** 로그인 없이 GET으로 볼 수 있는 경로. 팀 API 계약(docs/contracts/api) 기준. */
    static final String[] PUBLIC_GET_PATHS = {
            "/api/concerts", "/api/concerts/**",
            "/api/drops", "/api/drops/*",
            "/api/auctions", "/api/auctions/*", "/api/auctions/*/bids", "/api/auctions/*/result",
            "/api/fan-meetings", "/api/fan-meetings/*",
            "/actuator/health", "/actuator/health/**",
            // perf 프로필에서만 노출된다. 관리 포트를 보안 그룹으로 막는다 (application-perf.yml)
            "/actuator/prometheus",
    };

    /** 토큰 없이 부르는 인증 API. refresh, logout은 Access Token이 만료된 뒤에도 불려야 한다. */
    static final String[] AUTH_PUBLIC_POST_PATHS = {
            "/api/auth/signup", "/api/auth/login", "/api/auth/refresh", "/api/auth/logout",
    };

    /** 에이전트가 회원 대신 부를 수 있는 드롭 API. 점유 취소는 한정 재고를 잃으므로 넣지 않는다. */
    private static final String AGENT_RESERVATION_PATH = "/api/drops/*/reservations/agent";
    private static final String AGENT_QUEUE_ENTRY_PATH = "/api/drops/*/queue/entries";
    private static final String[] AGENT_GET_PATHS = {
            "/api/drops/*/queue/me", "/api/drops/*/reservations/*",
    };

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, JsonMapper jsonMapper, Clock clock)
            throws Exception {
        JsonSecurityErrorHandler errorHandler = new JsonSecurityErrorHandler(jsonMapper, clock);
        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, AUTH_PUBLIC_POST_PATHS).permitAll()
                        .requestMatchers(HttpMethod.GET, PUBLIC_GET_PATHS).permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        // perf 프로필에서만 노출된다 (#448). 덤프에 비밀값이 들어 있으므로 관리자만 받는다.
                        .requestMatchers("/actuator/heapdump").hasRole("ADMIN")
                        // 주최자 API는 주최자와 관리자만. 본인 것인지는 각 도메인 서비스가 확인한다.
                        .requestMatchers("/api/organizer/**").hasAnyRole("ORGANIZER", "ADMIN")
                        // 크레딧 모의 출금은 주최자와 관리자만 (#624).
                        .requestMatchers(HttpMethod.POST, "/api/me/credit-withdrawals").hasAnyRole("ORGANIZER", "ADMIN")
                        // 경매 등록·수정·삭제는 주최자와 관리자만. 본인 경매인지는 경매 서비스가 확인한다.
                        .requestMatchers(HttpMethod.POST, "/api/auctions").hasAnyRole("ORGANIZER", "ADMIN")
                        .requestMatchers(HttpMethod.PATCH, "/api/auctions/*").hasAnyRole("ORGANIZER", "ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/auctions/*").hasAnyRole("ORGANIZER", "ADMIN")
                        // 에이전트에게 여는 API. 새 API는 여기 적기 전까지 에이전트에게 닫혀 있다.
                        .requestMatchers(HttpMethod.POST, AGENT_RESERVATION_PATH).hasRole(JwtTokenProvider.AGENT_ROLE)
                        .requestMatchers(HttpMethod.POST, AGENT_QUEUE_ENTRY_PATH).authenticated()
                        .requestMatchers(HttpMethod.GET, AGENT_GET_PATHS).authenticated()
                        // authenticated()만 두면 에이전트 토큰도 결제와 환불까지 통과한다.
                        .anyRequest().access(AuthorizationManagers.allOf(
                                AuthenticatedAuthorizationManager.authenticated(),
                                AuthorizationManagers.not(
                                        AuthorityAuthorizationManager.hasRole(JwtTokenProvider.AGENT_ROLE)))))
                .oauth2ResourceServer(oauth2 -> oauth2
                        .bearerTokenResolver(bearerTokenResolver())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint(errorHandler)
                        .accessDeniedHandler(errorHandler))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(errorHandler)
                        .accessDeniedHandler(errorHandler));
        return http.build();
    }

    @Bean
    public JwtDecoder jwtDecoder(JwtTokenProvider tokenProvider) {
        return tokenProvider.decoder();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new LoginMemberArgumentResolver());
        resolvers.add(new AgentDelegationArgumentResolver());
    }

    /**
     * refresh, logout은 만료된 Access Token이 헤더에 함께 와도 무시한다.
     * 그렇지 않으면 공개 경로여도 만료 토큰 때문에 401이 나서 재발급을 못 한다.
     */
    private BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
        return request -> {
            String uri = request.getRequestURI();
            if (uri.equals("/api/auth/refresh") || uri.equals("/api/auth/logout")) {
                return null;
            }
            return delegate.resolve(request);
        };
    }

    private JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(JwtTokenProvider.ROLE_CLAIM);
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }
}
