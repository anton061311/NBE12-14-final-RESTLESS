package com.restless.notification.application;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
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

    /** 여러 수신자를 작업 하나로 받아 순서대로 저장한다. 한 수신자의 실패는 다음 수신자를 막지 않는다. */
    public <T> void submitMany(List<T> items, Function<T, String> key, Consumer<T> work) {
        if (items.isEmpty()) return;
        List<T> batch = List.copyOf(items);
        try {
            executor.execute(() -> {
                for (T item : batch) {
                    try {
                        work.accept(item);
                    } catch (Exception e) {
                        log.error("알림 저장 실패 key={}", key.apply(item), e);
                        metrics.failure("save");
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            for (T item : batch) {
                log.error("알림 저장 대기열이 가득 차 버립니다 key={}", key.apply(item));
                metrics.failure("rejected");
            }
        }
    }

    /** DB에서 다음 커서를 이어 읽어 수신자를 처리한다. 전체 수신자를 한 작업으로 예약한다. */
    public <T> void submitPaged(String key, int pageSize, BiFunction<Long, Integer, List<T>> fetchAfter,
                                Function<T, Long> id, Function<T, String> itemKey, Consumer<T> work) {
        if (pageSize < 1) throw new IllegalArgumentException("pageSize must be positive");
        try {
            executor.execute(() -> {
                long afterId = 0;
                while (true) {
                    List<T> page;
                    try {
                        page = List.copyOf(fetchAfter.apply(afterId, pageSize));
                    } catch (Exception e) {
                        log.error("알림 수신자 조회 실패 key={} afterId={}", key, afterId, e);
                        metrics.failure("save");
                        return;
                    }
                    if (page.isEmpty()) return;
                    for (T item : page) {
                        try {
                            work.accept(item);
                        } catch (Exception e) {
                            log.error("알림 저장 실패 key={}", itemKey.apply(item), e);
                            metrics.failure("save");
                        }
                    }
                    long lastId = id.apply(page.getLast());
                    if (lastId <= afterId) {
                        log.error("알림 수신자 페이지 커서가 진행하지 않습니다 key={} afterId={} lastId={}", key, afterId, lastId);
                        metrics.failure("save");
                        return;
                    }
                    afterId = lastId;
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("알림 저장 대기열이 가득 차 버립니다 key={}", key);
            metrics.failure("rejected");
        }
    }
}
