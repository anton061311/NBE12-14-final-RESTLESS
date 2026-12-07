package com.restless.fanmeeting.application;

import com.restless.fanmeeting.domain.FanMeetingOrder;
import java.time.Instant;

/**
 * 알림 요청 1건 (transactions.md 11절). type은 WINNER(추첨 당첨) 또는 PROMOTION(승격).
 * free면 결제 대신 참가 확정을 안내한다.
 */
public record NotificationRequest(String type, Long eventId, Long orderId, Long userId, Instant paymentDeadline,
                                  Instant issuedAt, boolean free) {

    public static NotificationRequest winner(FanMeetingOrder order) {
        return of("WINNER", order);
    }

    public static NotificationRequest promotion(FanMeetingOrder order) {
        return of("PROMOTION", order);
    }

    private static NotificationRequest of(String type, FanMeetingOrder order) {
        return new NotificationRequest(type, order.getEventId(), order.getId(), order.getUserId(),
                order.paymentDeadline(), order.getIssuedAt(), order.isFree());
    }
}
