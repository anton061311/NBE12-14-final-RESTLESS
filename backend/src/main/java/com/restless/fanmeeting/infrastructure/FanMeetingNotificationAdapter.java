package com.restless.fanmeeting.infrastructure;

import com.restless.fanmeeting.application.NotificationRequest;
import com.restless.fanmeeting.application.NotificationRequestPort;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationWriter;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 당첨·승격을 알림함에 저장하고 구조화 로그로 남긴다. 로그에 회원 정보는 넣지 않는다. */
@Component
@RequiredArgsConstructor
public class FanMeetingNotificationAdapter implements NotificationRequestPort {

    private static final Logger log = LoggerFactory.getLogger(FanMeetingNotificationAdapter.class);
    private static final DateTimeFormatter DEADLINE = DateTimeFormatter.ofPattern("M월 d일 HH:mm", Locale.KOREAN)
            .withZone(ZoneId.of("Asia/Seoul"));
    private final NotificationDispatcher dispatcher;
    private final NotificationWriter writer;
    private final FanMeetingEventRepository events;

    @Override
    public void request(List<NotificationRequest> requests) {
        if (requests.isEmpty()) return;
        requests.forEach(request -> log.info("FANMEETING_NOTIFICATION type={} eventId={} orderId={} paymentDeadline={}",
                request.type(), request.eventId(), request.orderId(), request.paymentDeadline()));
        Map<Long, String> titles = new HashMap<>();
        dispatcher.submitMany(requests, request -> "FANMEETING:" + request.orderId(), request -> {
            String eventTitle = titles.computeIfAbsent(request.eventId(), id -> events.findTitleById(id).orElseThrow());
            String type = switch (request.type()) {
                case "WINNER" -> "FANMEETING_WON";
                case "PROMOTION" -> "FANMEETING_PROMOTED";
                default -> throw new IllegalArgumentException("알 수 없는 팬미팅 알림 종류입니다.");
            };
            String title = request.type().equals("WINNER") ? "팬미팅에 당첨됐어요" : "예비에서 당첨으로 바뀌었어요";
            String body = eventTitle + ": " + DEADLINE.format(request.paymentDeadline())
                    + (request.free() ? "까지 참가를 확정해 주세요." : "까지 결제를 완료해 주세요.");
            writer.save(new com.restless.notification.application.NotificationRequest(request.userId(), type,
                    title, body, "FAN_MEETING", request.eventId(), type + ":" + request.orderId(),
                    null, request.issuedAt()));
        });
    }
}
