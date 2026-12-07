package com.restless.notification.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.notification.domain.Notification;
import com.restless.notification.infrastructure.NotificationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationQueryService {
    private static final int READ_BATCH_SIZE = 500;
    private final NotificationRepository notifications;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final NotificationUserLock userLock;

    @Transactional(readOnly = true)
    public NotificationPage page(Long userId, int page, int size) {
        var result = notifications.findByUserId(userId, PageRequest.of(page, size,
                Sort.by(Sort.Direction.DESC, "occurredAt").and(Sort.by(Sort.Direction.DESC, "id"))));
        List<NotificationItem> items = result.getContent().stream().map(NotificationItem::from).toList();
        return new NotificationPage(items, result.getNumber(), result.getSize(), result.getTotalElements(),
                result.getTotalPages());
    }

    @Transactional(readOnly = true)
    public UnreadCount unreadCount(Long userId) {
        return new UnreadCount(notifications.countByUserIdAndReadAtIsNull(userId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void read(Long userId, Long notificationId) {
        userLock.acquire(userId);
        Instant now = clock.instant();
        int changed = jdbc.update("""
                UPDATE notifications SET read_at = ?, collapse_key = NULL, updated_at = ?
                 WHERE notification_id = ? AND user_id = ? AND read_at IS NULL
                """, NotificationWriter.utc(now), NotificationWriter.utc(now), notificationId, userId);
        if (changed == 0 && notifications.findByIdAndUserId(notificationId, userId).isEmpty()) {
            throw new BusinessException(ErrorCode.NOTIFICATION_NOT_FOUND);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void readAll(Long userId) {
        Long maxId = notifications.findMaximumId(userId);
        if (maxId == null) return;
        userLock.acquire(userId);
        Instant now = clock.instant();
        // 범위 조건으로 바로 바꾸면 index merge가 다른 회원의 행까지 잠가 교착한다 (L-08). 잠금 없이 골라 PK로만 바꾼다.
        // 같은 회원의 저장과 읽음은 회원 잠금으로 막혀 있어 고른 뒤에 바뀌지 않는다.
        List<Long> unreadIds = jdbc.queryForList("""
                SELECT notification_id FROM notifications
                 WHERE user_id = ? AND notification_id <= ? AND read_at IS NULL ORDER BY notification_id
                """, Long.class, userId, maxId);
        jdbc.batchUpdate("""
                UPDATE notifications SET read_at = ?, collapse_key = NULL, updated_at = ?
                 WHERE notification_id = ? AND read_at IS NULL
                """, unreadIds, READ_BATCH_SIZE, (statement, id) -> {
            statement.setObject(1, NotificationWriter.utc(now));
            statement.setObject(2, NotificationWriter.utc(now));
            statement.setLong(3, id);
        });
    }

    public record NotificationPage(List<NotificationItem> items, int page, int size, long totalElements, int totalPages) {}
    public record UnreadCount(long unreadCount) {}
    public record NotificationItem(Long notificationId, String type, String title, String body, String targetType,
                                   Long targetId, boolean read, Instant occurredAt) {
        static NotificationItem from(Notification n) {
            return new NotificationItem(n.getId(), n.getType(), n.getTitle(), n.getBody(), n.getTargetType(),
                    n.getTargetId(), n.getReadAt() != null, n.getOccurredAt());
        }
    }
}
