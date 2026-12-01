package com.restless.credit.application;

import java.time.Instant;

public record CreditRefundResultEvent(Long userId, Long chargeId, int attempt, long amount, boolean completed,
                                      Instant occurredAt) {
}
