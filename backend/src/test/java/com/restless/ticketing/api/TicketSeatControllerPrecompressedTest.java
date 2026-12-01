package com.restless.ticketing.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.restless.ticketing.application.TicketReservationQueryService;
import com.restless.ticketing.application.TicketSeatQueryService;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("좌석 공유 응답의 미리 만든 gzip 전송")
class TicketSeatControllerPrecompressedTest {
    private static final byte[] JSON = ("[\"" + "seat".repeat(1000) + "\"]").getBytes(StandardCharsets.UTF_8);
    private static final byte[] GZIP = "precompressed-gzip".getBytes(StandardCharsets.UTF_8);

    private final TicketSeatResponseCache cache = mock(TicketSeatResponseCache.class);
    private final TicketSeatController controller = new TicketSeatController(
            mock(TicketSeatQueryService.class), mock(TicketReservationQueryService.class), cache);

    private ResponseEntity<?> call(String path, String acceptEncoding, boolean filterEnabled, boolean status) throws Exception {
        when(cache.enabled()).thenReturn(true);
        when(cache.get(1L)).thenReturn(new TicketSeatResponseCache.SeatResponse(JSON, GZIP));
        when(cache.getStates(1L)).thenReturn(new TicketSeatResponseCache.SeatResponse(JSON, GZIP));
        var request = new MockHttpServletRequest("GET", path);
        if (acceptEncoding != null) request.addHeader(HttpHeaders.ACCEPT_ENCODING, acceptEncoding);
        AtomicReference<ResponseEntity<?>> result = new AtomicReference<>();
        new TicketSeatCompressionFilter(filterEnabled).doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            var httpRequest = (jakarta.servlet.http.HttpServletRequest) req;
            result.set(status ? controller.getSeatStates(1L, httpRequest) : controller.getSeats(1L, httpRequest));
        });
        return result.get();
    }

    @Test
    @DisplayName("gzip을 받으면 좌석·상태 응답 모두 미리 만든 gzip 바이트를 Content-Encoding과 함께 직접 보낸다 (#584)")
    void sendsCachedGzipBytesDirectly() throws Exception {
        for (boolean status : new boolean[] {false, true}) {
            String path = status ? "/api/performances/1/seats/status" : "/api/performances/1/seats";
            ResponseEntity<?> response = call(path, "gzip", true, status);
            assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
            assertThat((byte[]) response.getBody()).isSameAs(GZIP);
        }
    }

    @Test
    @DisplayName("gzip을 받지 않거나 압축 필터가 꺼져 있으면 JSON을 그대로 보낸다")
    void sendsJsonWhenGzipIsNotUsed() throws Exception {
        for (Object[] c : new Object[][] {{"identity", true}, {null, true}, {"gzip", false}}) {
            ResponseEntity<?> response = call("/api/performances/1/seats", (String) c[0], (Boolean) c[1], false);
            assertThat(response.getHeaders().containsHeader(HttpHeaders.CONTENT_ENCODING)).isFalse();
            assertThat((byte[]) response.getBody()).isSameAs(JSON);
        }
    }
}
