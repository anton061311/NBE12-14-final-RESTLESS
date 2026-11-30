package com.restless.ticketing.api;

import com.restless.auth.LoginMember;
import com.restless.ticketing.api.dto.TicketCheckoutResponse;
import com.restless.ticketing.application.TicketCheckoutService;
import com.restless.ticketing.api.dto.TicketReservationRequest;
import com.restless.ticketing.application.dto.TicketReservationInfo;
import com.restless.ticketing.application.dto.TicketReservationDetail;
import com.restless.ticketing.application.TicketReservationQueryService;
import com.restless.ticketing.application.TicketReservationService;
import com.restless.ticketing.application.queue.TicketQueueService;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ticket-reservations")
@RequiredArgsConstructor
public class TicketReservationController {

    private final TicketCheckoutService ticketCheckoutService;
    private final TicketReservationService ticketReservationService;
    private final TicketReservationQueryService ticketReservationQueryService;
    // 대기열을 켰을 때만 있다 (ADR-0010). 꺼져 있으면 선점은 지금과 같다.
    private final ObjectProvider<TicketQueueService> queue;

    @GetMapping("/active")
    public List<TicketReservationDetail> getActive(@LoginMember Long userId) {
        return ticketReservationQueryService.getActive(userId);
    }

    @GetMapping("/{reservationId}")
    public TicketReservationDetail getDetail(@LoginMember Long userId,
                                             @PathVariable("reservationId") Long reservationId) {
        return ticketReservationQueryService.getDetail(userId, reservationId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TicketReservationInfo reserve(@LoginMember Long userId,
                                         @RequestHeader("Idempotency-Key") String requestKey,
                                         @Valid @RequestBody TicketReservationRequest request,
                                         @RequestHeader(value = TicketQueuePassInterceptor.PASS_HEADER, required = false) String pass) {
        // 새 선점은 입장권이 있어야 한다(ADR-0010 Q4). 선점 트랜잭션과 사전 거절보다 먼저 본다.
        queue.ifAvailable(q -> q.requirePass(userId, request.performanceId(), pass));
        return ticketReservationService.reserve(userId, requestKey, request.performanceId(), request.seatIds());
    }

    @PostMapping("/{reservationId}/checkout")
    public TicketCheckoutResponse checkout(@LoginMember Long userId,
                                            @PathVariable("reservationId") Long reservationId) {
        return TicketCheckoutResponse.from(ticketCheckoutService.checkout(userId, reservationId));
    }

    @DeleteMapping("/{reservationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@LoginMember Long userId, @PathVariable("reservationId") Long reservationId) {
        ticketReservationService.cancel(userId, reservationId);
    }
}
