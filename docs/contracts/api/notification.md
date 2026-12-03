# 알림 API

> 담당: 천종원
>
> 상태: 구현 (#626). 정책은 [알림 정책](../../domains/notification/README.md)을 따른다.
>
> 관련 코드: `backend/src/main/java/com/restless/notification/api/NotificationController.java`
>
> 마지막 확인: 2026-12-01 (#683, #684, #685 구현과 대조)

모든 API는 로그인이 필요하고 본인 알림만 다룬다. 오류 응답 형식은 [README 공통 규칙 3](README.md#공통-규칙)을 따른다.

| Method | Endpoint | 기능 | 구현 |
|---|---|---|---|
| GET | `/api/me/notifications?page=&size=` | 알림함. 최근 순 | 구현 |
| GET | `/api/me/notifications/unread-count` | 안 읽은 개수 | 구현 |
| POST | `/api/me/notifications/{notificationId}/read` | 읽음 처리 | 구현 |
| POST | `/api/me/notifications/read-all` | 모두 읽음 처리 | 구현 |

## 알림함

작은 목록은 `size=5`로 같은 API를 쓴다. 기본 20, 최대 100이다. 벗어나면 400 `INVALID_REQUEST`다.

```json
{
  "items": [
    {
      "notificationId": 12,
      "type": "AUCTION_OUTBID",
      "title": "더 높은 입찰이 나왔어요",
      "body": "한정판 포스터 경매의 현재 최고가는 60,000 크레딧이에요.",
      "targetType": "AUCTION",
      "targetId": 7,
      "read": false,
      "occurredAt": "2026-11-30T09:00:00Z"
    }
  ],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1
}
```

- `targetType`: `AUCTION`(경매 상세), `CREDIT_CHARGE`(구매 내역), `FAN_MEETING`(팬미팅 결과, #683), `TICKET`(내 티켓, #684), `ORDER`(주문 내역, #684, #685). `PAYMENT_OPERATION_REVIEW`(결제 ID, 관리자 운영 확인 최초 등록)도 제공한다. 이 값은 `/admin/payment-reviews`로 이동하며 읽음 처리한다. 값이 늘 수 있으므로 화면은 모르는 값이면 이동하지 않는다. 이동할 주소는 화면이 정한다.
- 정렬은 `occurredAt` 내림차순, 같으면 `notificationId` 내림차순이다.

## 안 읽은 개수

```json
{ "unreadCount": 3 }
```

## 읽음 처리

- 응답 204. 이미 읽은 알림이어도 204다.
- 없거나 다른 회원의 알림이면 404 `NOTIFICATION_NOT_FOUND`.
- 모두 읽음은 요청을 처리할 때 있던 알림만 바꾼다. 응답 204.
