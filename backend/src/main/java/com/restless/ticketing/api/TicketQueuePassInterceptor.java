package com.restless.ticketing.api;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.ticketing.application.queue.TicketQueueService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 좌석 조회 3개(/seats, /seats/status, /booking-availability) 앞에서 입장권을 확인한다 (ADR-0010 Q4).
 * 대기열을 켰을 때만 등록된다({@link TicketQueueWebConfig}). 응답 공유(ADR-0008·0009)는 그대로 쓰고 확인만 앞에 붙는다.
 * 새 선점은 회차가 본문에 있어 {@link TicketReservationController}에서 확인한다.
 */
class TicketQueuePassInterceptor implements HandlerInterceptor {
    static final String PASS_HEADER = "Queue-Pass";

    private final TicketQueueService queue;

    TicketQueuePassInterceptor(TicketQueueService queue) {
        this.queue = queue;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        @SuppressWarnings("unchecked")
        Map<String, String> variables = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        Long performanceId = parse(variables == null ? null : variables.get("performanceId"));
        queue.requirePass(currentUserId(), performanceId, request.getHeader(PASS_HEADER));
        return true;
    }

    private static Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        Long id = parse(jwt.getSubject());
        if (id == null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        return id;
    }

    private static Long parse(String value) {
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
