package com.restless.notification.application;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class NotificationCleanupScheduler {
    private static final Logger log = LoggerFactory.getLogger(NotificationCleanupScheduler.class);
    private final NotificationCleanupService cleanup;
    private final NotificationMetrics metrics;
    private final Clock clock;
    private final NotificationExecutor executor;

    public NotificationCleanupScheduler(NotificationCleanupService cleanup, NotificationMetrics metrics, Clock clock,
                                        @Qualifier("notificationCleanupExecutor") NotificationExecutor executor) {
        this.cleanup = cleanup;
        this.metrics = metrics;
        this.clock = clock;
        this.executor = executor;
    }

    @Scheduled(cron = "${restless.notification.cleanup-cron:0 0 3 * * *}", zone = "Asia/Seoul")
    public void scheduleCleanup() {
        try {
            executor.execute(this::runCleanup);
        } catch (RejectedExecutionException e) {
            log.error("알림 정리 작업을 대기열에 넣지 못했습니다", e);
            metrics.failure("cleanup");
        }
    }

    private void runCleanup() {
        try {
            var cutoff = clock.instant().minus(Duration.ofDays(90));
            while (cleanup.deleteExpiredBatch(cutoff) == NotificationCleanupService.BATCH_SIZE) {
                // 각 1,000건 삭제는 별도 트랜잭션으로 커밋한다.
            }
        } catch (Exception e) {
            log.error("오래된 알림 정리 실패", e);
            metrics.failure("cleanup");
        }
    }
}
