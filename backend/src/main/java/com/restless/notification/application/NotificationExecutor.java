package com.restless.notification.application;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Spring 기본 실행기와 분리해 알림 작업만 처리하는 bounded thread pool. */
public class NotificationExecutor {
    private final ThreadPoolTaskExecutor delegate;

    public NotificationExecutor(int threads, int queueCapacity, String threadPrefix) {
        delegate = new ThreadPoolTaskExecutor();
        delegate.setCorePoolSize(threads);
        delegate.setMaxPoolSize(threads);
        delegate.setQueueCapacity(queueCapacity);
        delegate.setThreadNamePrefix(threadPrefix);
        delegate.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        delegate.setWaitForTasksToCompleteOnShutdown(true);
        delegate.setAwaitTerminationSeconds(10);
        delegate.initialize();
    }

    public void execute(Runnable work) {
        delegate.execute(work);
    }

    public int queueSize() {
        return delegate.getThreadPoolExecutor().getQueue().size();
    }

    public void shutdown() {
        delegate.shutdown();
    }
}
