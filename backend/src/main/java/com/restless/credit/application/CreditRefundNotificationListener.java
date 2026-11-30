package com.restless.credit.application;

import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import java.text.NumberFormat;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 환불 완료·거절을 알림으로 저장한다 (docs/domains/notification). */
@Component
@RequiredArgsConstructor
public class CreditRefundNotificationListener {
    private final NotificationDispatcher dispatcher;
    private final NotificationWriter notifications;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRefundResult(CreditRefundResultEvent event) {
        dispatcher.submit("REFUND_RESULT:" + event.chargeId() + ":" + event.attempt(), () -> {
            boolean completed = event.completed();
            String key = completed ? "REFUNDED:" + event.chargeId()
                    : "REFUND_REJECTED:" + event.chargeId() + ":" + event.attempt();
            String type = completed ? "CREDIT_REFUNDED" : "CREDIT_REFUND_REJECTED";
            String title = completed ? "크레딧 환불이 완료됐어요" : "크레딧 환불이 거절됐어요";
            String amount = NumberFormat.getIntegerInstance(Locale.KOREA).format(event.amount());
            String body = completed ? "충전 크레딧 " + amount + "의 환불이 완료됐어요."
                    : "충전 크레딧 " + amount + "이 지갑으로 복구됐어요.";
            notifications.save(new NotificationRequest(event.userId(), type, title, body,
                    "CREDIT_CHARGE", event.chargeId(), key, null, event.occurredAt()));
        });
    }
}
