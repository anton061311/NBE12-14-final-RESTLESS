package com.restless.ticketing.api;

import com.restless.auth.LoginMember;
import com.restless.ticketing.application.queue.TicketQueueService;
import com.restless.ticketing.application.queue.TicketQueueService.QueueView;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 티켓팅 예매 오픈 대기열 API (ADR-0010 실험). {@code restless.ticketing.queue.enabled=true}일 때만 등록되고, 꺼져 있으면 404다.
 *
 * <p>대기표는 응답 본문으로 받고 순번 조회 때 {@code Queue-Ticket} 헤더로 보낸다. 주소창·접근 기록에 남지 않게 쿼리 문자열에 넣지 않는다.
 * 화면은 대기표를 페이지 메모리에만 둔다(새로고침하면 새 번호).
 */
@RestController
@RequestMapping("/api/performances/{performanceId}/queue")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
public class TicketQueueController {
    static final String TICKET_HEADER = "Queue-Ticket";

    private final TicketQueueService queue;

    @PostMapping
    public QueueView enter(@LoginMember Long userId, @PathVariable Long performanceId) {
        return queue.enter(userId, performanceId);
    }

    @GetMapping("/status")
    public QueueView status(@LoginMember Long userId, @PathVariable Long performanceId,
                            @RequestHeader(TICKET_HEADER) String ticket) {
        return queue.status(userId, performanceId, ticket);
    }
}
