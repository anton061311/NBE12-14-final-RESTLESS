package com.restless.drop.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.restless.drop.domain.Drop;
import com.restless.drop.infrastructure.DropNotificationRecipient;
import com.restless.drop.infrastructure.DropRepository;
import com.restless.drop.infrastructure.DropReservationRepository;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationExecutor;
import com.restless.notification.application.NotificationMetrics;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import com.restless.order.application.OrderService;
import com.restless.order.application.OrderView;
import com.restless.order.domain.OrderStatus;
import com.restless.order.domain.OrderType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

class DropNotificationListenerTest {
    private final NotificationExecutor executor = new NotificationExecutor(1, 1, "drop-notification-test-");
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final NotificationWriter writer = mock(NotificationWriter.class);
    private final DropReservationRepository reservations = mock(DropReservationRepository.class);
    private final DropRepository drops = mock(DropRepository.class);
    private final OrderService orders = mock(OrderService.class);
    private final DropNotificationListener listener = new DropNotificationListener(
            new NotificationDispatcher(executor, new NotificationMetrics(executor, registry)), writer,
            reservations, drops, orders);

    @AfterEach
    void close() {
        executor.shutdown();
        registry.close();
    }

    @Test
    void 취소_수신자는_한_작업으로_페이지를_나눠_저장하고_주문_상태를_검사한다() {
        Drop drop = drop("한정 상품");
        when(drops.findById(7L)).thenReturn(Optional.of(drop));
        when(reservations.findNotificationRecipients(eq(7L), anyLong(), any(Pageable.class))).thenAnswer(invocation -> {
            long after = invocation.getArgument(1);
            int size = ((Pageable) invocation.getArgument(2)).getPageSize();
            return LongStream.rangeClosed(1, 2_000).filter(id -> id > after).limit(size)
                    .mapToObj(id -> new DropNotificationRecipient(id, id, id)).toList();
        });
        when(orders.find(anyLong())).thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            OrderStatus status = id == 3 ? OrderStatus.REFUND_PENDING : id == 4 ? OrderStatus.REFUNDED
                    : id == 5 ? OrderStatus.REFUND_REVIEW : OrderStatus.PAID;
            return Optional.of(order(id, status));
        });
        doThrow(new IllegalStateException("한 명 저장 실패")).when(writer)
                .save(argThat(request -> request != null && request.userId() == 500L));

        listener.onCancelled(new DropCancelledEvent(7L, Instant.parse("2026-12-01T00:00:00Z")));
        executor.shutdown();

        verify(writer, times(1_998)).save(any());
        verify(drops, times(1)).findById(7L);
        assertThat(failure("save")).isEqualTo(1);
        assertThat(failure("rejected")).isZero();
    }

    @Test
    void 페이지_조회가_실패하면_앞_페이지는_저장하고_다음_사람_제목_조회는_다시_시도한다() {
        Drop drop = drop("다시 조회 상품");
        when(drops.findById(8L)).thenThrow(new IllegalStateException("임시 조회 실패")).thenReturn(Optional.of(drop));
        when(reservations.findNotificationRecipients(eq(8L), anyLong(), any(Pageable.class))).thenAnswer(invocation -> {
            long after = invocation.getArgument(1);
            if (after == 0L) return List.of(
                    new DropNotificationRecipient(1L, 101L, 201L),
                    new DropNotificationRecipient(2L, 102L, 202L));
            throw new IllegalStateException("다음 쪽 조회 실패");
        });
        when(orders.find(anyLong())).thenAnswer(invocation -> Optional.of(order((Long) invocation.getArgument(0), OrderStatus.PAID)));

        listener.onCancelled(new DropCancelledEvent(8L, Instant.EPOCH));
        executor.shutdown();

        verify(writer, times(1)).save(any());
        verify(drops, times(2)).findById(8L);
        assertThat(failure("save")).isEqualTo(2); // 첫 제목 조회와 다음 쪽 조회가 각각 한 번 실패
        assertThat(failure("rejected")).isZero();
    }

    @Test
    void 결과_알림은_점유가_아닌_주문을_대상으로_구매자에게_저장한다() {
        Drop drop = drop("한정 상품");
        when(drops.findById(9L)).thenReturn(Optional.of(drop));

        listener.onReservationResult(new DropReservationResultEvent(DropReservationResultEvent.Result.PAYMENT_CONFIRMED,
                11L, 9L, 22L, 33L, 44L, false, Instant.EPOCH));
        executor.shutdown();

        ArgumentCaptor<NotificationRequest> saved = ArgumentCaptor.forClass(NotificationRequest.class);
        verify(writer).save(saved.capture());
        assertThat(saved.getValue().userId()).isEqualTo(33L);
        assertThat(saved.getValue().targetType()).isEqualTo("ORDER");
        assertThat(saved.getValue().targetId()).isEqualTo(22L);
        assertThat(saved.getValue().eventKey()).isEqualTo("DROP_PAYMENT_CONFIRMED:44");
    }

    @Test
    void 취소_알림도_점유가_아닌_주문을_대상으로_구매자에게_저장한다() {
        Drop drop = drop("한정 상품");
        when(drops.findById(9L)).thenReturn(Optional.of(drop));
        when(reservations.findNotificationRecipients(eq(9L), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(new DropNotificationRecipient(11L, 33L, 22L))).thenReturn(List.of());
        when(orders.find(22L)).thenReturn(Optional.of(order(22L, OrderStatus.PAID)));

        listener.onCancelled(new DropCancelledEvent(9L, Instant.EPOCH));
        executor.shutdown();

        ArgumentCaptor<NotificationRequest> saved = ArgumentCaptor.forClass(NotificationRequest.class);
        verify(writer).save(saved.capture());
        assertThat(saved.getValue().userId()).isEqualTo(33L);
        assertThat(saved.getValue().targetId()).isEqualTo(22L);
        assertThat(saved.getValue().eventKey()).isEqualTo("DROP_CANCELLED:11");
    }

    private double failure(String stage) {
        return registry.get("notification.failure").tag("stage", stage).counter().count();
    }

    private static Drop drop(String title) {
        Drop drop = mock(Drop.class);
        when(drop.getTitle()).thenReturn(title);
        return drop;
    }

    private static OrderView order(long id, OrderStatus status) {
        return new OrderView(id, id, OrderType.DROP, status, 1_000L);
    }
}
