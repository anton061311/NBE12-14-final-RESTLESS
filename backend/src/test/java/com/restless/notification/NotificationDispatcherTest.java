package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationExecutor;
import com.restless.notification.application.NotificationMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class NotificationDispatcherTest {
    @Test
    void 페이지_수신자는_한_작업에서_커서로_끝까지_읽고_한_명_실패해도_계속한다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-paged-test-");
        var registry = new SimpleMeterRegistry();
        var dispatcher = new NotificationDispatcher(executor, new NotificationMetrics(executor, registry));
        var cursors = new CopyOnWriteArrayList<Long>();
        var saved = new CopyOnWriteArrayList<Long>();
        CountDownLatch finished = new CountDownLatch(1);
        try {
            dispatcher.submitPaged("paged", 2, (after, size) -> {
                cursors.add(after);
                return java.util.stream.LongStream.rangeClosed(1, 5).filter(id -> id > after).limit(size)
                        .mapToObj(id -> id).toList();
            }, id -> id, id -> "item:" + id, id -> {
                if (id == 3L) throw new IllegalStateException("recipient failed");
                saved.add(id);
                if (id == 5L) finished.countDown();
            });
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            executor.shutdown();
            assertThat(cursors).containsExactly(0L, 2L, 4L, 5L);
            assertThat(saved).containsExactly(1L, 2L, 4L, 5L);
            assertThat(registry.get("notification.failure").tag("stage", "save").counter().count()).isEqualTo(1);
            assertThat(registry.get("notification.failure").tag("stage", "rejected").counter().count()).isZero();
        } finally {
            executor.shutdown();
            registry.close();
        }
    }

    @Test
    void 페이지_조회가_실패하면_먼저_읽은_쪽은_저장하고_실패_메트릭은_한_번_남긴다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-paged-query-test-");
        var registry = new SimpleMeterRegistry();
        var dispatcher = new NotificationDispatcher(executor, new NotificationMetrics(executor, registry));
        var saved = new CopyOnWriteArrayList<Long>();
        var calls = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(1);
        try {
            dispatcher.submitPaged("paged-query", 2, (after, size) -> {
                if (calls.getAndIncrement() == 0) return List.of(1L, 2L);
                throw new IllegalStateException("query failed");
            }, id -> id, id -> "item:" + id, id -> { saved.add(id); finished.countDown(); });
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            executor.shutdown();
            assertThat(saved).containsExactly(1L, 2L);
            assertThat(calls).hasValue(2);
            assertThat(registry.get("notification.failure").tag("stage", "save").counter().count()).isEqualTo(1);
        } finally {
            executor.shutdown();
            registry.close();
        }
    }

    @Test
    void 페이지_작업이_대기열에서_거절되면_수신자_수와_무관하게_한_번_센다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-paged-reject-test-");
        var registry = new SimpleMeterRegistry();
        var dispatcher = new NotificationDispatcher(executor, new NotificationMetrics(executor, registry));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var queries = new AtomicInteger();
        try {
            dispatcher.submit("running", () -> {
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            dispatcher.submit("queued", () -> { });
            dispatcher.submitPaged("paged-rejected", 10, (after, size) -> {
                queries.incrementAndGet();
                return List.of(1L);
            }, id -> id, id -> "item:" + id, id -> { });
            assertThat(queries).hasValue(0);
            assertThat(registry.get("notification.failure").tag("stage", "rejected").counter().count()).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdown();
            registry.close();
        }
    }

    @Test
    void 한_작업으로_대량_수신자를_저장하고_실패한_사람_뒤도_계속한다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-batch-test-");
        var registry = new SimpleMeterRegistry();
        var metrics = new NotificationMetrics(executor, registry);
        var dispatcher = new NotificationDispatcher(executor, metrics);
        AtomicInteger saved = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(1);
        CountDownLatch regularFinished = new CountDownLatch(1);
        try {
            List<Integer> recipients = java.util.stream.IntStream.range(0, 2_000).boxed().toList();
            dispatcher.submit("regular", regularFinished::countDown);
            dispatcher.submitMany(recipients, id -> "order:" + id, id -> {
                if (id == 1000) throw new IllegalStateException("one recipient failed");
                saved.incrementAndGet();
                if (id == 1999) finished.countDown();
            });
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(regularFinished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(saved).hasValue(1_999);
            assertThat(registry.get("notification.failure").tag("stage", "save").counter().count()).isEqualTo(1);
            assertThat(registry.get("notification.failure").tag("stage", "rejected").counter().count()).isZero();
        } finally {
            executor.shutdown();
            registry.close();
        }
    }

    @Test
    void 대기열이_차서_버린_여러_명_작업은_받는_사람_수만큼_센다() throws Exception {
        NotificationExecutor executor = new NotificationExecutor(1, 1, "notification-batch-reject-test-");
        var registry = new SimpleMeterRegistry();
        var dispatcher = new NotificationDispatcher(executor, new NotificationMetrics(executor, registry));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger saved = new AtomicInteger();
        try {
            dispatcher.submit("running", () -> {
                started.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            dispatcher.submit("queued", () -> { });
            dispatcher.submitMany(List.of(1, 2, 3), id -> "order:" + id, id -> saved.incrementAndGet());
            assertThat(registry.get("notification.failure").tag("stage", "rejected").counter().count()).isEqualTo(3);
            assertThat(saved).hasValue(0);
        } finally {
            release.countDown();
            executor.shutdown();
            registry.close();
        }
    }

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
