package com.restless.ticketing.application;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "restless.ticketing.organizer-refund.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class TicketOrganizerRefundScheduler {
    private final TicketOrganizerRefundJob job;

    @Scheduled(cron = "${restless.ticketing.organizer-refund.cron:0 30 0 * * *}", zone = "Asia/Seoul")
    public void run() { job.runOnce(); }
}
