package com.restless.ticketing.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class TicketOrganizerCancellationTest {
    @Test
    void cancelsIssuedTicketAtOrganizerCancellationTime() {
        Instant now = Instant.parse("2026-11-30T00:00:00Z");
        Ticket ticket = Ticket.issue(1L, 2L, 3L, 1000, now);
        ticket.cancelForOrganizer(now.plusSeconds(1));
        assertThat(ticket.getStatus()).isEqualTo("CANCELLED");
        assertThat(ticket.getCancelledAt()).isEqualTo(now.plusSeconds(1));
    }

    @Test
    void rejectsAlreadyUsedOrCancelledTicket() {
        Instant now = Instant.parse("2026-11-30T00:00:00Z");
        Ticket used = Ticket.issue(1L, 2L, 3L, 1000, "USED", now);
        assertThatThrownBy(() -> used.cancelForOrganizer(now)).isInstanceOf(IllegalStateException.class);
        Ticket cancelled = Ticket.issue(1L, 2L, 4L, 1000, now);
        cancelled.cancelForOrganizer(now);
        assertThatThrownBy(() -> cancelled.cancelForOrganizer(now)).isInstanceOf(IllegalStateException.class);
    }
}
