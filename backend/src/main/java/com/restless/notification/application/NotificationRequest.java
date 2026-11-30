package com.restless.notification.application;

import java.time.Instant;

public record NotificationRequest(Long userId, String type, String title, String body, String targetType,
                                  Long targetId, String eventKey, String collapseKey, Instant occurredAt) {
}
