package com.restless.concert.application.dto;

import java.time.Instant;

public record TicketNotificationPerformance(String concertTitle, Instant startsAt, String venueTimezone) { }
