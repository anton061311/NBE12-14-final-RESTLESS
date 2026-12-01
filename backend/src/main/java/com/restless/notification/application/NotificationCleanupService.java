package com.restless.notification.application;

import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationCleanupService {
    static final int BATCH_SIZE = 1_000;
    private final JdbcTemplate jdbc;

    /** created_at 인덱스 순서로 지운다. 하위 조회로 고르면 남은 행까지 훑으며 잠근다. */
    @Transactional
    public int deleteExpiredBatch(Instant cutoff) {
        return jdbc.update("DELETE FROM notifications WHERE created_at < ? ORDER BY created_at LIMIT " + BATCH_SIZE,
                NotificationWriter.utc(cutoff));
    }
}
