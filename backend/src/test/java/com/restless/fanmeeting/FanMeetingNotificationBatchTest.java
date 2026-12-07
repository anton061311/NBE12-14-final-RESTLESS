package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.fanmeeting.application.NotificationRequest;
import com.restless.fanmeeting.application.NotificationRequestPort;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "restless.notification.queue-capacity=1")
class FanMeetingNotificationBatchTest extends FanMeetingApiSupport {
    @Autowired NotificationRequestPort requests;
    @Autowired MeterRegistry meters;

    @Test
    void 수신자_수가_작은_대기열보다_커도_단일_작업으로_전원_저장한다(CapturedOutput ignored) throws Exception {
        Long eventId = createEvent(true);
        int recipients = 20;
        String emailPrefix = "fm-notification-batch-" + UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.batchUpdate("""
                INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at)
                VALUES (?, 'hash', 'batch', 'USER', 'ACTIVE', ?, ?)
                """, java.util.stream.IntStream.range(0, recipients).boxed().toList(), 100,
                (statement, index) -> {
                    statement.setString(1, emailPrefix + "-" + index + "@example.com");
                    statement.setTimestamp(2, now);
                    statement.setTimestamp(3, now);
                });
        List<Long> users = jdbc.queryForList("SELECT id FROM users WHERE email LIKE ? ORDER BY id", Long.class,
                emailPrefix + "-%@example.com");
        assertThat(users).hasSize(recipients);

        Instant issuedAt = Instant.now();
        List<NotificationRequest> batch = java.util.stream.IntStream.range(0, recipients).mapToObj(index ->
                new NotificationRequest("WINNER", eventId, (long) index + 1, users.get(index),
                        issuedAt.plus(Duration.ofHours(1)), issuedAt, false)).toList();
        double rejectedBefore = meters.counter("notification.failure", "stage", "rejected").count();
        requests.request(batch);

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
                jdbc.queryForObject("""
                        SELECT COUNT(*) FROM notifications n JOIN users u ON u.id = n.user_id
                         WHERE u.email LIKE ? AND n.type = 'FANMEETING_WON'
                        """, Integer.class, emailPrefix + "-%@example.com")).isEqualTo(recipients));
        assertThat(meters.counter("notification.failure", "stage", "rejected").count()).isEqualTo(rejectedBefore);
    }
}
