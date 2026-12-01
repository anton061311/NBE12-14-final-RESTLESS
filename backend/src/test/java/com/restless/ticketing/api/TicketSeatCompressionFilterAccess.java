package com.restless.ticketing.api;

import jakarta.servlet.http.HttpServletRequest;

/** 다른 패키지의 필터 테스트가 미리 만든 gzip을 보내도 되는지 확인할 수 있게 한다. */
public final class TicketSeatCompressionFilterAccess {
    private TicketSeatCompressionFilterAccess() { }

    public static boolean sendsPrecompressed(HttpServletRequest request, byte[] body) {
        return TicketSeatCompressionFilter.sendsPrecompressed(request, body);
    }
}
