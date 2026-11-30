package com.restless.ticketing.application.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.restless.ticketing.application.queue.TicketQueueTokens.Pass;
import com.restless.ticketing.application.queue.TicketQueueTokens.WaitingTicket;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("대기표·입장권 서명 (ADR-0010)")
class TicketQueueTokensTest {
    private static final String KEY = "test-signing-key-test-signing-key-0123";
    private final TicketQueueTokens tokens = new TicketQueueTokens(KEY);

    @Test
    @DisplayName("서명한 대기표와 입장권은 같은 키로 그대로 읽힌다")
    void roundTrips() {
        WaitingTicket ticket = new WaitingTicket(7, 3, 120, 40, 1_764_460_800_000L);
        Pass pass = new Pass(7, 3, 1_764_461_700_000L);

        assertThat(tokens.readTicket(tokens.sign(ticket))).contains(ticket);
        assertThat(tokens.readPass(tokens.sign(pass))).contains(pass);
        assertThat(new TicketQueueTokens(KEY).readPass(tokens.sign(pass))).contains(pass);
    }

    @Test
    @DisplayName("다른 키, 바꾼 내용, 종류가 다른 토큰, 형식이 틀린 값은 읽지 않는다")
    void rejectsForgedOrMalformed() {
        String pass = tokens.sign(new Pass(7, 3, 1_764_461_700_000L));
        String ticket = tokens.sign(new WaitingTicket(7, 3, 120, 40, 1L));

        assertThat(new TicketQueueTokens(KEY + "x").readPass(pass)).isEmpty();
        String forgedBody = Base64.getUrlEncoder().withoutPadding().encodeToString("P|8|3|1764461700000".getBytes());
        assertThat(tokens.readPass(forgedBody + pass.substring(pass.indexOf('.')))).isEmpty();
        assertThat(tokens.readPass(ticket)).isEmpty();
        assertThat(tokens.readTicket(pass)).isEmpty();
        for (String bad : new String[] {null, "", ".", "abc", "a.b.c", "!!.!!", "x".repeat(600)}) {
            assertThat(tokens.readPass(bad)).isEmpty();
            assertThat(tokens.readTicket(bad)).isEmpty();
        }
    }

    @Test
    @DisplayName("서명 키가 32바이트보다 짧으면 만들지 않는다")
    void rejectsShortKey() {
        assertThatThrownBy(() -> new TicketQueueTokens("short")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TicketQueueTokens(null)).isInstanceOf(IllegalStateException.class);
    }
}
