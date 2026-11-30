package com.restless.notification.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
public class NotificationExecutorConfiguration {
    @Bean(name = "notificationExecutor", destroyMethod = "shutdown")
    NotificationExecutor notificationExecutor(
            @Value("${restless.notification.threads:2}") int threads,
            @Value("${restless.notification.queue-capacity:1000}") int queueCapacity) {
        return new NotificationExecutor(threads, queueCapacity, "notification-save-");
    }

    @Bean(name = "notificationCleanupExecutor", destroyMethod = "shutdown")
    NotificationExecutor notificationCleanupExecutor() {
        return new NotificationExecutor(1, 1, "notification-cleanup-");
    }
}
