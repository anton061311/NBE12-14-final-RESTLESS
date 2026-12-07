package com.restless.drop.application;

import com.restless.drop.domain.Drop;
import com.restless.drop.infrastructure.DropNotificationRecipient;
import com.restless.drop.infrastructure.DropRepository;
import com.restless.drop.infrastructure.DropReservationRepository;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import com.restless.order.application.OrderService;
import com.restless.order.domain.OrderStatus;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 드롭의 취소와 결제·환불 결과를 커밋 뒤 알림으로 남긴다. 조회와 저장은 모두 알림 스레드에서 한다. */
@Component
@RequiredArgsConstructor
public class DropNotificationListener {
    private static final int PAGE_SIZE = 100;
    private static final String CANCELLED_TITLE = "드롭 판매가 취소됐어요";

    private final NotificationDispatcher dispatcher;
    private final NotificationWriter writer;
    private final DropReservationRepository reservations;
    private final DropRepository drops;
    private final OrderService orders;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onCancelled(DropCancelledEvent event) {
        DropTitleCache title = new DropTitleCache(event.dropId());
        dispatcher.submitPaged("DROP_CANCELLED:" + event.dropId(), PAGE_SIZE,
                (afterId, size) -> reservations.findNotificationRecipients(event.dropId(), afterId,
                        PageRequest.of(0, size)), DropNotificationRecipient::reservationId,
                recipient -> "DROP_CANCELLED:" + recipient.reservationId(), recipient -> {
                    var order = orders.find(recipient.orderId()).orElse(null);
                    if (order == null || (order.status() != OrderStatus.PAID && order.status() != OrderStatus.REFUND_REVIEW)) return;
                    String name = title.get();
                    writer.save(new NotificationRequest(recipient.userId(), "DROP_CANCELLED", CANCELLED_TITLE,
                            cancelledBody(name), "ORDER",
                            recipient.orderId(), "DROP_CANCELLED:" + recipient.reservationId(), null, event.cancelledAt()));
                });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReservationResult(DropReservationResultEvent event) {
        dispatcher.submit("DROP:" + event.result() + ":" + event.reservationId(), () -> {
            Drop drop = drops.findById(event.dropId()).orElseThrow();
            boolean cancelled = drop.isCancelled();
            DropReservationResultEvent.Result result = event.result();
            String type = "DROP_" + result;
            String key = eventKey(event);
            String title = title(result);
            String body = body(result, drop.getTitle(), event.retryable(), cancelled);
            if (result == DropReservationResultEvent.Result.PAYMENT_CONFIRMED && cancelled) {
                type = "DROP_CANCELLED";
                key = "DROP_CANCELLED:" + event.reservationId();
                title = CANCELLED_TITLE;
                body = cancelledBody(drop.getTitle());
            }
            writer.save(new NotificationRequest(event.userId(), type, title, body, "ORDER", event.orderId(), key,
                    null, event.occurredAt()));
        });
    }

    private static String cancelledBody(String dropTitle) {
        return "「" + dropTitle + "」 판매 취소로 환불이 진행돼요. 주문 내역을 확인해 주세요.";
    }

    private static String eventKey(DropReservationResultEvent event) {
        return switch (event.result()) {
            case REFUNDED -> "DROP_REFUNDED:" + event.reservationId();
            case REFUND_REJECTED -> "DROP_REFUND_REJECTED:" + event.reservationId() + ":" + epochMicros(event.occurredAt());
            case PAYMENT_CONFIRMED -> "DROP_PAYMENT_CONFIRMED:" + event.paymentId();
            case PAYMENT_FAILED -> "DROP_PAYMENT_FAILED:" + event.paymentId();
            case PAYMENT_REFUNDED -> "DROP_PAYMENT_REFUNDED:" + event.reservationId();
        };
    }

    private static long epochMicros(Instant instant) {
        var truncated = instant.truncatedTo(ChronoUnit.MICROS);
        return Math.addExact(Math.multiplyExact(truncated.getEpochSecond(), 1_000_000L), truncated.getNano() / 1_000);
    }

    private static String title(DropReservationResultEvent.Result result) {
        return switch (result) {
            case REFUNDED -> "드롭 환불이 완료됐어요";
            case REFUND_REJECTED -> "드롭 환불 확인이 필요해요";
            case PAYMENT_CONFIRMED -> "드롭 구매가 확정됐어요";
            case PAYMENT_FAILED -> "드롭 결제에 실패했어요";
            case PAYMENT_REFUNDED -> "드롭 결제가 환불됐어요";
        };
    }

    private static String body(DropReservationResultEvent.Result result, String dropTitle,
                               boolean retryable, boolean cancelled) {
        return switch (result) {
            case REFUNDED -> cancelled
                    ? "「" + dropTitle + "」 판매 취소로 환불이 완료됐어요."
                    : "「" + dropTitle + "」 환불이 완료됐어요.";
            case REFUND_REJECTED -> "「" + dropTitle + "」 환불이 확정되지 않았어요. 주문 내역을 확인해 주세요.";
            case PAYMENT_CONFIRMED -> "「" + dropTitle + "」 결제가 확인되어 구매가 확정됐어요.";
            case PAYMENT_FAILED -> cancelled
                    ? "「" + dropTitle + "」 판매가 취소되어 구매가 완료되지 않았어요."
                    : retryable
                        ? "「" + dropTitle + "」 결제에 실패했어요. 기한 안에 다시 결제해 주세요."
                        : "「" + dropTitle + "」 결제에 실패해 구매가 완료되지 않았어요.";
            case PAYMENT_REFUNDED -> cancelled
                    ? "「" + dropTitle + "」 판매 취소로 결제 금액이 환불됐어요."
                    : "「" + dropTitle + "」 결제가 확정되지 않아 결제 금액이 환불됐어요.";
        };
    }

    private final class DropTitleCache {
        private final Long dropId;
        private String value;

        private DropTitleCache(Long dropId) { this.dropId = dropId; }

        private String get() {
            if (value == null) value = drops.findById(dropId).map(Drop::getTitle).orElseThrow();
            return value;
        }
    }
}
