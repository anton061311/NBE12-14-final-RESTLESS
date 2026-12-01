package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.restless.notification.application.NotificationCleanupService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class NotificationCleanupTest extends NotificationTestSupport {
    @Autowired NotificationCleanupService cleanup;

    @Test
    void 오래된_알림을_경계_포함하지_않고_천_건_단위로_삭제한다() {
        Long owner = user();
        Instant cutoff = Instant.parse("2026-11-30T00:00:00Z");
        Instant older = cutoff.minusSeconds(1);
        Instant exact = cutoff;
        Instant newer = cutoff.plusSeconds(1);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 1_001; i++) rows.add(row(owner, "old:" + i, older));
        rows.add(row(owner, "exact", exact));
        rows.add(row(owner, "new", newer));
        jdbc.batchUpdate("""
                INSERT INTO notifications(user_id,type,title,body,target_type,target_id,event_key,occurred_at,created_at,updated_at)
                VALUES(?, 'AUCTION_WON', 'title', 'body', 'AUCTION', 1, ?, ?, ?, ?)
                """, rows);

        assertThat(cleanup.deleteExpiredBatch(cutoff)).isEqualTo(1_000);
        assertThat(cleanup.deleteExpiredBatch(cutoff)).isEqualTo(1);
        assertThat(notificationCount(owner)).isEqualTo(2);
    }

    private Object[] row(Long userId, String eventKey, Instant at) {
        Timestamp timestamp = Timestamp.from(at);
        return new Object[]{userId, eventKey, timestamp, timestamp, timestamp};
    }
}
