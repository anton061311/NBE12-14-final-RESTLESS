package com.restless.payment.application;

import com.restless.member.application.MemberService;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class PaymentOperationReviewNotificationListener {
    private static final Logger log = LoggerFactory.getLogger(PaymentOperationReviewNotificationListener.class);
    private final MemberService members;
    private final NotificationDispatcher dispatcher;
    private final NotificationWriter notifications;
    private final MeterRegistry meters;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRegistered(PaymentOperationReviewRegisteredEvent event) {
        String key = "PAYMENT_REVIEW:" + event.paymentId();
        // 수신자 조회도 전용 스레드에서 수행해 결제 연결을 붙잡은 채 다른 연결을 빌리지 않는다.
        dispatcher.submitPaged(key, 100, (afterId, size) -> {
            var ids = members.activeAdminIdsAfter(afterId, size);
            if (afterId == 0 && ids.isEmpty()) {
                log.error("Payment operation review has no active admin recipient paymentId={}", event.paymentId());
                meters.counter("payment.operation_review.notification.failure", "reason", "no_admin").increment();
            }
            return ids;
        }, id -> id, id -> key + ":" + id, id -> notifications.save(new NotificationRequest(
                id, "PAYMENT_OPERATION_REVIEW", "결제 처리 지연 확인이 필요합니다",
                "결제 #" + event.paymentId() + " (" + event.payableType() + " #" + event.payableId()
                        + ")의 승인 결과 처리가 지연되고 있습니다. 관리자 운영 확인 목록을 확인해 주세요.",
                "PAYMENT_OPERATION_REVIEW", event.paymentId(), key, null, event.occurredAt())));
    }
}
