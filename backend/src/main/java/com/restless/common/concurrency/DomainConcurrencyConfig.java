package com.restless.common.concurrency;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DomainConcurrencyProperties.class)
@ConditionalOnProperty(name = "restless.concurrency.enabled", havingValue = "true")
public class DomainConcurrencyConfig {

    /** TraceIdFilter 바로 뒤, Security 앞이다. 거절 응답에 traceId가 들어가고 토큰 검증 비용도 아낀다. */
    @Bean
    FilterRegistrationBean<DomainConcurrencyFilter> domainConcurrencyFilter(
            DomainConcurrencyProperties properties, JsonMapper jsonMapper, Clock clock, MeterRegistry registry) {
        var registration = new FilterRegistrationBean<>(
                new DomainConcurrencyFilter(properties, jsonMapper, clock, registry));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.addUrlPatterns("/api/*");
        return registration;
    }
}
