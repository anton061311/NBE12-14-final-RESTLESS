package com.restless.drop.application;

import java.time.Instant;

public record DropCancelledEvent(Long dropId, Instant cancelledAt) { }
