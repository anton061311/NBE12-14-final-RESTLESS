package com.restless.ticketing.api;

import com.restless.ticketing.application.queue.TicketQueueService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 대기열을 켰을 때만 좌석 조회 3개에 입장권 확인을 붙인다 (ADR-0010). 꺼져 있으면 좌석 조회는 지금과 같다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
class TicketQueueWebConfig implements WebMvcConfigurer {
    private final TicketQueueService queue;

    TicketQueueWebConfig(TicketQueueService queue) {
        this.queue = queue;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new TicketQueuePassInterceptor(queue)).addPathPatterns(
                "/api/performances/*/seats", "/api/performances/*/seats/status", "/api/performances/*/booking-availability");
    }
}
