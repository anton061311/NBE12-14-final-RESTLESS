package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationExecutor;
import com.restless.notification.application.NotificationMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NotificationDispatcherTest {
    @Test
    void 가득_찬_대기열은_요청_스레드에서_대신_실행하지_않고_버리며_메트릭을_남긴다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-test-");
        var registry = new SimpleMeterRegistry();
        var metrics = new NotificationMetrics(executor, registry);
        var dispatcher = new NotificationDispatcher(executor, metrics);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch queuedFinished = new CountDownLatch(1);
        AtomicReference<String> firstThread = new AtomicReference<>();
        AtomicReference<String> rejectedThread = new AtomicReference<>();
        try {
            dispatcher.submit("test", () -> {
                firstThread.set(Thread.currentThread().getName());
                started.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            dispatcher.submit("test", queuedFinished::countDown);
            dispatcher.submit("test", () -> rejectedThread.set(Thread.currentThread().getName()));
            assertThat(rejectedThread.get()).isNull();
            assertThat(registry.get("notification.failure").tag("stage", "rejected").counter().count()).isEqualTo(1);
            assertThat(registry.get("notification.queue.length").gauge().value()).isEqualTo(1);
            assertThat(firstThread.get()).startsWith("notification-test-");
        } finally {
            release.countDown();
            assertThat(queuedFinished.await(2, TimeUnit.SECONDS)).isTrue();
            executor.shutdown();
            registry.close();
        }
    }
}
