package com.restless.notification.application;

import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class NotificationDispatcher {
    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);
    private final NotificationExecutor executor;
    private final NotificationMetrics metrics;

    public NotificationDispatcher(@Qualifier("notificationExecutor") NotificationExecutor executor,
                                  NotificationMetrics metrics) {
        this.executor = executor;
        this.metrics = metrics;
    }

    /** key는 실패 로그에서 어떤 알림인지 찾는 데 쓴다. */
    public void submit(String key, Runnable work) {
        try {
            executor.execute(() -> {
                try {
                    work.run();
                } catch (Exception e) {
                    log.error("알림 저장 실패 key={}", key, e);
                    metrics.failure("save");
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("알림 저장 대기열이 가득 차 버립니다 key={}", key);
            metrics.failure("rejected");
        }
    }
}
