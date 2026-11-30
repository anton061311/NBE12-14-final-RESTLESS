package com.restless.notification.application;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 알림 저장. 같은 회원의 저장과 읽음은 {@link NotificationUserLock}으로 한 줄로 세우고, 잠금 안에서 잠그지 않는 조회로 있는지 확인한 뒤 넣거나 바꾼다.
 *
 * <p>{@code INSERT ... ON DUPLICATE KEY UPDATE}를 쓰지 않는다. 보조 UNIQUE에 간격 잠금을 잡아 다른 회원의 저장과 교착한다 (L-07).
 * UNIQUE 제약은 마지막 방어로 남는다. 격리 수준은 앞 작업의 커밋을 보고 간격 잠금을 줄이도록 READ COMMITTED다.
 */
@Service
@RequiredArgsConstructor
public class NotificationWriter {
    private final JdbcTemplate jdbc;
    private final NotificationMetrics metrics;
    private final NotificationUserLock userLock;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void save(NotificationRequest n) {
        userLock.acquire(n.userId());
        if (exists(n)) return;
        Unread unread = n.collapseKey() == null ? null : findUnread(n);
        if (unread == null) {
            insert(n);
        } else if (isNewer(n, unread)) {
            update(n, unread.id());
        } else {
            return;
        }
        metrics.saved(n.type());
    }

    private boolean exists(NotificationRequest n) {
        return !jdbc.queryForList("SELECT notification_id FROM notifications WHERE user_id = ? AND event_key = ?",
                Long.class, n.userId(), n.eventKey()).isEmpty();
    }

    private Unread findUnread(NotificationRequest n) {
        List<Unread> found = jdbc.query("""
                SELECT notification_id, event_key, occurred_at FROM notifications WHERE user_id = ? AND collapse_key = ?
                """, (rs, row) -> new Unread(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class)),
                n.userId(), n.collapseKey());
        return found.isEmpty() ? null : found.getFirst();
    }

    /** 사건 시각이 늦은 쪽이 최신이다. 같으면 사건 키 끝의 번호(입찰 ID)가 큰 쪽이다. */
    private static boolean isNewer(NotificationRequest n, Unread unread) {
        int compared = utc(n.occurredAt()).compareTo(unread.occurredAt());
        return compared > 0 || (compared == 0 && sequence(n.eventKey()) > sequence(unread.eventKey()));
    }

    private static long sequence(String eventKey) {
        return Long.parseLong(eventKey.substring(eventKey.lastIndexOf(':') + 1));
    }

    private void insert(NotificationRequest n) {
        jdbc.update("""
                INSERT INTO notifications
                    (user_id, type, title, body, target_type, target_id, event_key, collapse_key,
                     occurred_at, read_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, n.userId(), n.type(), n.title(), n.body(), n.targetType(), n.targetId(), n.eventKey(),
                n.collapseKey(), utc(n.occurredAt()));
    }

    private void update(NotificationRequest n, long id) {
        jdbc.update("""
                UPDATE notifications
                   SET title = ?, body = ?, target_type = ?, target_id = ?, event_key = ?, occurred_at = ?,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE notification_id = ?
                """, n.title(), n.body(), n.targetType(), n.targetId(), n.eventKey(), utc(n.occurredAt()), id);
    }

    /** DB 정밀도(마이크로초)로 자른 UTC 시각. Timestamp는 서버 시간대로 저장돼 쓰지 않는다. */
    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private record Unread(long id, String eventKey, LocalDateTime occurredAt) {
    }
}
