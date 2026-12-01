package com.restless.fanmeeting.application;

import com.restless.fanmeeting.infrastructure.FanMeetingEventRepository;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 팬미팅 주문 결과를 알림으로 저장한다 (docs/domains/notification). 요청 스레드에서는 DB를 쓰지 않는다. */
@Component
@RequiredArgsConstructor
public class FanMeetingNotificationListener {
    private final NotificationDispatcher dispatcher;
    private final NotificationWriter writer;
    private final FanMeetingEventRepository events;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderResult(FanMeetingOrderResultEvent event) {
        dispatcher.submit("FANMEETING:" + event.result() + ":" + event.orderId(), () -> {
            String title = events.findTitleById(event.eventId()).orElseThrow();
            String type = "FANMEETING_" + event.result();
            String key = switch (event.result()) {
                case EXPIRED -> "FANMEETING_EXPIRED:" + event.orderId();
                case PAYMENT_CONFIRMED -> "FANMEETING_PAYMENT_CONFIRMED:" + event.paymentId();
                case PAYMENT_FAILED -> "FANMEETING_PAYMENT_FAILED:" + event.paymentId();
                case REFUNDED -> "FANMEETING_REFUNDED:" + event.orderId();
            };
            String body = switch (event.result()) {
                case EXPIRED -> title + ": 기한 안에 참가가 확정되지 않아 당첨이 취소됐어요.";
                case PAYMENT_CONFIRMED -> title + ": 결제가 확인되어 참가가 확정됐어요.";
                case PAYMENT_FAILED -> title + ": 결제하지 못했어요. 기한 안에 다시 결제해 주세요.";
                case REFUNDED -> title + ": 참가가 확정되지 않아 결제 금액을 환불했어요.";
            };
            writer.save(new NotificationRequest(event.userId(), type, notificationTitle(event.result()), body,
                    "FAN_MEETING", event.eventId(), key, null, event.occurredAt()));
        });
    }

    private static String notificationTitle(FanMeetingOrderResultEvent.Result result) {
        return switch (result) {
            case EXPIRED -> "팬미팅 당첨이 취소됐어요";
            case PAYMENT_CONFIRMED -> "팬미팅 참가가 확정됐어요";
            case PAYMENT_FAILED -> "팬미팅 결제에 실패했어요";
            case REFUNDED -> "팬미팅 결제가 환불됐어요";
        };
    }
}
