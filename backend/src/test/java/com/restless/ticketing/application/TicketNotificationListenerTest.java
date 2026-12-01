package com.restless.ticketing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.restless.concert.application.ConcertQueryService;
import com.restless.concert.application.dto.TicketNotificationPerformance;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationExecutor;
import com.restless.notification.application.NotificationMetrics;
import com.restless.notification.application.NotificationWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 예매자가 많은 회차 취소. 실제 대기열(크기 1)과 가짜 저장소를 쓴다. */
class TicketNotificationListenerTest {
    private final NotificationExecutor executor = new NotificationExecutor(1, 1, "ticket-notification-test-");
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final NotificationWriter writer = mock(NotificationWriter.class);
    private final ConcertQueryService concerts = mock(ConcertQueryService.class);
    private final TicketNotificationListener listener = new TicketNotificationListener(
            new NotificationDispatcher(executor, new NotificationMetrics(executor, registry)), writer, concerts);

    @AfterEach
    void close() {
        executor.shutdown();
        registry.close();
    }

    @Test
    void 예매자가_대기열보다_많아도_작업_하나로_전원에게_저장하고_공연은_한_번만_조회한다() {
        when(concerts.getTicketNotificationPerformance(1L)).thenReturn(performance());
        doThrow(new IllegalStateException("한 명 실패")).when(writer).save(argThat(r -> r != null && r.userId() == 500L));

        listener.onPerformanceCancelled(cancelled(2_000));
        executor.shutdown();

        verify(writer, times(2_000)).save(any());
        verify(concerts, times(1)).getTicketNotificationPerformance(1L);
        assertThat(failures("rejected")).isZero();
        assertThat(failures("save")).isEqualTo(1);
    }

    @Test
    void 공연_조회가_한_번_실패해도_다음_사람부터_다시_조회해_저장한다() {
        when(concerts.getTicketNotificationPerformance(1L)).thenThrow(new IllegalStateException("일시 오류"))
                .thenReturn(performance());

        listener.onPerformanceCancelled(cancelled(3));
        executor.shutdown();

        verify(writer, times(2)).save(any());
        assertThat(failures("save")).isEqualTo(1);
    }

    private double failures(String stage) {
        return registry.get("notification.failure").tag("stage", stage).counter().count();
    }

    private static TicketNotificationPerformance performance() {
        return new TicketNotificationPerformance("공연", Instant.parse("2026-12-10T11:00:00Z"), "Asia/Seoul");
    }

    private static TicketPerformanceCancelledEvent cancelled(int count) {
        List<TicketPerformanceCancelledEvent.Recipient> recipients = LongStream.rangeClosed(1, count)
                .mapToObj(id -> new TicketPerformanceCancelledEvent.Recipient(id, id, false)).toList();
        return new TicketPerformanceCancelledEvent(1L, Instant.parse("2026-12-01T00:00:00Z"), recipients);
    }
}
