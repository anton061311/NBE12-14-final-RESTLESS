package com.restless.notification.api;

import com.restless.auth.LoginMember;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.notification.application.NotificationQueryService;
import com.restless.notification.application.NotificationQueryService.NotificationPage;
import com.restless.notification.application.NotificationQueryService.UnreadCount;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me/notifications")
@RequiredArgsConstructor
public class NotificationController {
    private final NotificationQueryService notifications;

    @GetMapping
    public NotificationPage page(@LoginMember Long userId, @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "page는 0 이상, size는 1에서 100 사이여야 합니다.",
                    Map.of("page", page, "size", size));
        }
        return notifications.page(userId, page, size);
    }

    @GetMapping("/unread-count")
    public UnreadCount unreadCount(@LoginMember Long userId) {
        return notifications.unreadCount(userId);
    }

    @PostMapping("/{notificationId}/read")
    public ResponseEntity<Void> read(@LoginMember Long userId, @PathVariable Long notificationId) {
        notifications.read(userId, notificationId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-all")
    public ResponseEntity<Void> readAll(@LoginMember Long userId) {
        notifications.readAll(userId);
        return ResponseEntity.noContent().build();
    }
}
