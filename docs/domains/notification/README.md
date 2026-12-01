# 알림

> 관련 코드: `backend/src/main/java/com/restless/notification/`, `AuctionNotificationListener`, `CreditRefundNotificationListener`, `frontend/src/components/NotificationBell.tsx`, `frontend/src/app/(main)/me/notifications/`
>
> 상태: 구현 (2026-11-30, #626)

담당자: 천종원. 구조를 고른 이유는 [ADR-0013](../../decisions/0013-notification.md), API는 [notification.md](../../contracts/api/notification.md).

## 1. 범위

네 도메인이 함께 쓰는 공통 모듈이다. 이번에는 **경매와 크레딧만** 연결한다. 다른 도메인은 담당자가 나중에 연결한다. 이메일, 푸시, 알림용 SSE, 관심 경매의 시작·마감 알림은 범위 밖이다.

## 2. 종류

| type | 받는 사람 | 사건 | `event_key` | 이동 |
|---|---|---|---|---|
| `AUCTION_OUTBID` | 이전 최고 입찰자 | 더 높은 입찰 수락, 크레딧 해제 | `OUTBID:<추월된 입찰 ID>` | 경매 상세 |
| `AUCTION_WON` | 낙찰자 | 낙찰 | `WON:<경매 ID>` | 경매 상세 |
| `AUCTION_SOLD` | 판매자 | 낙찰, 대금 입금 | `SOLD:<경매 ID>` | 경매 상세 |
| `AUCTION_UNSOLD` | 판매자 | 유찰 | `UNSOLD:<경매 ID>` | 경매 상세 |
| `CREDIT_REFUNDED` | 회원 | 환불 완료 | `REFUNDED:<충전 주문 ID>` | 구매 내역 |
| `CREDIT_REFUND_REJECTED` | 회원 | 환불 거절, 크레딧 복구 | `REFUND_REJECTED:<충전 주문 ID>:<시도 번호>` | 구매 내역 |

## 3. 규칙

| 항목 | 결정 |
|---|---|
| 중복 | 같은 회원·같은 `event_key`는 한 번만 저장한다 |
| 추월 묶기 | 같은 경매의 안 읽은 추월 알림이 있으면 새로 만들지 않고 최신 내용으로 바꾼다. 읽은 뒤의 추월은 새 알림이다. 더 오래된 사건으로 덮어쓰지 않는다. 사건 시각이 같으면 입찰 ID가 큰 쪽이 최신이다 |
| 읽음 | 알림함에서 항목을 누르거나 "모두 읽음"을 누를 때. 되돌리지 않는다 |
| 보관 | 생긴 지 90일이 지나면 읽음과 상관없이 지운다. 매일 03:00(KST) |
| 유실 | 허용한다. 알림 실패가 입찰, 낙찰, 환불을 되돌리지 않는다 |

## 4. 화면

```text
오른쪽 위 알림 버튼 (안 읽은 개수)
  → 작은 목록 (최근 5개)
      → 항목을 누르면 알림함 페이지
          → 항목을 누르면 읽음 처리하고 경매 상세 또는 구매 내역으로 이동
```

안 읽은 개수는 **60초마다** 조회한다. 탭이 보일 때만 조회하고, 경매 상세 화면에서는 멈춘다. 처음 조회 시각을 0~60초로 흩어 동시에 몰리지 않게 한다. 로그인하지 않았으면 조회하지 않는다. 예외로 화면에서 알림을 읽은 직후에는 바로 한 번 조회한다.

안 읽은 개수가 늘면 종이 한 번 흔들리고 배지가 튄다 (#668). 접속 뒤 첫 조회에서 안 읽은 알림이 있어도 한 번 흔든다. 묶인 추월 알림이 새 내용으로 바뀐 것은 개수가 그대로라 흔들지 않는다. 동작 줄이기(`prefers-reduced-motion`)를 켜면 움직이지 않는다.

## 5. 데이터

`notifications` 테이블 하나다.

| 컬럼 | 내용 |
|---|---|
| `notification_id`, `user_id`, `type`, `title`, `body` | |
| `target_type`, `target_id` | 이동 대상 |
| `event_key` | `UNIQUE(user_id, event_key)` |
| `collapse_key` | 추월만 `OUTBID:<경매 ID>`. 읽으면 NULL로 바꾼다. `UNIQUE(user_id, collapse_key)`라 안 읽은 추월은 경매마다 하나다 |
| `occurred_at`, `read_at`, `created_at`, `updated_at` | |

인덱스: `(user_id, occurred_at)` 알림함, `(user_id, read_at)` 안 읽은 개수, `(created_at)` 보관 기간 삭제.

### 저장 동시성

저장과 읽음은 먼저 **회원별 잠금**(MySQL `GET_LOCK('notification:user:<회원 ID>')`, 최대 10초)을 잡는다. 커밋이나 롤백 뒤에 푼다. 잠금 안에서 잠그지 않는 조회로 같은 `event_key`와 안 읽은 추월이 있는지 보고, 넣거나 PK로 바꾼다. 격리 수준은 READ COMMITTED다.

`INSERT ... ON DUPLICATE KEY UPDATE`는 쓰지 않는다. 보조 UNIQUE에 간격 잠금을 잡아 **서로 다른 회원**의 저장끼리 교착했다 (#626 검토, 회원 8명 동시 저장·읽음 20회에서 13건 실패). "모두 읽음"도 REPEATABLE READ로 되돌리면 교착한다. `UNIQUE`는 마지막 방어다.

시각은 UTC `LocalDateTime`으로 저장한다. `Timestamp`는 서버 시간대로 저장돼 KST 로컬에서 9시간 어긋난다.

## 6. 관측

- `notification.saved{type}`, `notification.failure{stage}` (`stage` = `rejected` 대기열 초과, `save` 저장 실패, `cleanup` 삭제 실패), 저장 대기열 길이 `notification.queue.length`. 중복이거나 지난 사건이라 바꾸지 않았으면 `saved`를 올리지 않는다
- 낙찰·유찰 결과 수와 알림 수를 비교하는 누락 확인 쿼리(`backend/src/test/resources/harness/notification-missing-events.sql`)를 둔다. 실행 전에 `@notification_enabled_at`에 기능 배포 시각(UTC)을 넣는다. 추월은 묶여서 수를 비교할 수 없으므로 실패 메트릭으로 본다. 쿼리가 세지 못하는 유실도 있다 (서버가 커밋 직후 종료된 추월 알림)

## 7. 부하 (예측, 측정 전)

- 알림 저장: 수락된 입찰에만 생긴다. 2026-11-27 몰림(8,000~10,000건)에서 수락은 3~8건이었다. 입찰이 계속 수락되는 조건에서는 늘어나므로 도입 뒤 측정한다
- 안 읽은 개수 조회: 8,000명이 모두 일반 화면에 있으면 초당 약 133건이다. 1건에 CPU 1~2ms라고 가정하면 서버 1대(2 vCPU)의 약 7~13%다

## 8. 설정

| 설정 | 기본값 |
|---|---|
| `restless.notification.threads` | 2 |
| `restless.notification.queue-capacity` | 1000 |
| `restless.notification.cleanup-cron` | `0 0 3 * * *` (Asia/Seoul) |

## 9. 검증

| 확인 | 테스트 |
|---|---|
| 사건별 받는 사람·종류, 롤백, 누락 쿼리, 연결 풀 2개에서 동시 입찰 | `AuctionNotificationEventTest`, `CreditRefundNotificationEventTest` |
| 저장이 실패해도 입찰·종료·환불은 성공 | `AuctionNotificationFailureTest`, `CreditRefundNotificationEventTest` |
| 묶기, 순서 뒤바뀜, 같은 회원·여러 회원 동시 저장과 읽음, 모두 읽음이 이웃 회원을 막지 않음, UTC, 메트릭 | `NotificationWriterConcurrencyTest` |
| 대기열 초과 | `NotificationDispatcherTest` |
| 권한, 정렬, 페이지 | `NotificationApiTest` |
| 90일 경계와 묶음 삭제 | `NotificationCleanupTest` |

버그 주입(2026-12-01) 12개 중 11개를 테스트가 잡았다: 회원 잠금 제거, 모두 읽음 격리 수준, 오래된 사건 덮어쓰기, 읽어도 묶음 유지, CallerRuns, 커밋 전 발행, 유찰을 낙찰로 알림, 환불 거절 이벤트 누락, 다른 회원 알림 읽음, 추월 대상 오류, 모두 읽음이 다른 회원까지 처리. 저장의 격리 수준을 REPEATABLE READ로 되돌린 것은 잡지 못했다. 잠금 안에서 PK로만 바꾸므로 지금은 결과가 같은 방어 설정이다.
