# 알림

> 관련 코드: `backend/src/main/java/com/restless/notification/`, `AuctionNotificationListener`, `CreditRefundNotificationListener`, `FanMeetingNotificationListener`, `FanMeetingNotificationAdapter`, `TicketNotificationListener`, `DropNotificationListener`, `frontend/src/components/NotificationBell.tsx`, `frontend/src/app/(main)/me/notifications/`
>
> 상태: 구현 (2026-12-01, #626, #683, #684, #685)

담당자: 천종원. 구조를 고른 이유는 [ADR-0013](../../decisions/0013-notification.md), API는 [notification.md](../../contracts/api/notification.md).

## 1. 범위

네 도메인이 함께 쓰는 공통 모듈이다.

| 도메인 | 상태 |
|---|---|
| 경매, 크레딧 | 구현 (#626) |
| 팬미팅 | 구현 (#683) |
| 티켓팅 | 구현 (#684) |
| 드롭 | 구현 (#685) |

회원이 화면에서 바로 본 결과(결제 완료, 포기)는 알리지 않는다. 환불은 돈이 오간 기록이라 본인이 신청해 바로 끝나도 알린다. 결제가 "확인 중"이었다가 나중에 확정·실패한 경우는 알린다. 이메일, 푸시, 알림용 SSE, 관심 경매의 시작·마감, 응모 탈락, 기한 임박 알림은 범위 밖이다.

## 2. 종류

| type | 받는 사람 | 사건 | `event_key` | 이동 |
|---|---|---|---|---|
| `AUCTION_OUTBID` | 이전 최고 입찰자 | 더 높은 입찰 수락, 크레딧 해제 | `OUTBID:<추월된 입찰 ID>` | 경매 상세 |
| `AUCTION_WON` | 낙찰자 | 낙찰 | `WON:<경매 ID>` | 경매 상세 |
| `AUCTION_SOLD` | 판매자 | 낙찰, 대금 입금 | `SOLD:<경매 ID>` | 경매 상세 |
| `AUCTION_UNSOLD` | 판매자 | 유찰 | `UNSOLD:<경매 ID>` | 경매 상세 |
| `CREDIT_REFUNDED` | 회원 | 환불 완료 | `REFUNDED:<충전 주문 ID>` | 구매 내역 |
| `CREDIT_REFUND_REJECTED` | 회원 | 환불 거절, 크레딧 복구 | `REFUND_REJECTED:<충전 주문 ID>:<시도 번호>` | 구매 내역 |

팬미팅 (#683). 모두 팬미팅 결과 화면(`/fan-meetings/result?id=<행사 ID>`)으로 이동한다. `target_type`은 `FAN_MEETING`, `target_id`는 행사 ID다.

| type | 받는 사람 | 사건 | `event_key` |
|---|---|---|---|
| `FANMEETING_WON` | 당첨자 | 추첨 최종화. 본문에 결제 기한(KST) | `FANMEETING_WON:<주문 ID>` |
| `FANMEETING_PROMOTED` | 예비 | 승격. 본문에 결제 기한(KST) | `FANMEETING_PROMOTED:<주문 ID>` |
| `FANMEETING_EXPIRED` | 당첨자 | 기한 안에 결제하지 않아 당첨 취소 | `FANMEETING_EXPIRED:<주문 ID>` |
| `FANMEETING_PAYMENT_CONFIRMED` | 당첨자 | 확인 중이던 결제가 확정 | `FANMEETING_PAYMENT_CONFIRMED:<결제 ID>` |
| `FANMEETING_PAYMENT_FAILED` | 당첨자 | 확인 중이던 결제가 실패, 기한이 남아 다시 결제 가능 | `FANMEETING_PAYMENT_FAILED:<결제 ID>` |
| `FANMEETING_REFUNDED` | 당첨자 | 늦은 승인·금액 불일치로 확정하지 못한 결제의 자동 환불 완료 | `FANMEETING_REFUNDED:<주문 ID>` |

- 무료 행사의 당첨·승격 본문은 결제 대신 참가 확정을 안내한다.
- 확인 중이던 결제가 기한이 지난 뒤 실패하면 `FANMEETING_EXPIRED`만 보낸다.
- 늦은 승인·금액 불일치로 거절한 때는 알리지 않고 환불이 끝났을 때 한 번 알린다.
- 포기와 주문 상태를 바꾸지 않는 환불(현재 시도가 아닌 승인)은 알리지 않는다.

티켓팅 (#684).

| type | 사건 | `event_key` | `target_type`, 이동 |
|---|---|---|---|
| `TICKET_CANCELLED` | 주최 측의 공연·회차 취소 | `TICKET_CANCELLED:<예약 ID>` | `TICKET`(예약 ID), 내 티켓 |
| `TICKET_REFUNDED` | 환불 완료 | `TICKET_REFUNDED:<예약 ID>` | `TICKET`(예약 ID), 내 티켓 |
| `TICKET_REFUND_REJECTED` | 환불 거절, 확인 필요 | `TICKET_REFUND_REJECTED:<예약 ID>:<거절 시각 epoch 마이크로초>` | `ORDER`(주문 ID), 주문 내역 |
| `TICKET_PAYMENT_CONFIRMED` | 확인 중이던 결제가 확정 | `TICKET_PAYMENT_CONFIRMED:<결제 ID>` | `TICKET`(예약 ID), 내 티켓 |
| `TICKET_PAYMENT_FAILED` | 확인 중이던 결제가 실패 | `TICKET_PAYMENT_FAILED:<결제 ID>` | `ORDER`(주문 ID), 주문 내역 |
| `TICKET_PAYMENT_REFUNDED` | 확정하지 못한 결제의 자동 환불(보상 취소) 완료 | `TICKET_PAYMENT_REFUNDED:<예약 ID>` | `ORDER`(주문 ID), 주문 내역 |

- 취소 알림은 취소할 때 예약이 확정(`CONFIRMED`)이거나 환불 확인 필요(`REFUND_RECONCILING`)인 사람에게 보낸다. 환불 진행 중(`REFUND_PENDING`)이면 환불 결과만 알린다.
- `CONFIRMED`의 취소 알림은 결제 금액이 환불된다고 안내한다. `REFUND_RECONCILING`은 취소 배치의 자동 환불 대상이 아니므로 환불된다고 쓰지 않고 환불 확인이 필요하다고 안내한다.
- 취소된 회차의 결제가 나중에 승인되면 바로 확인됐든 확인 중이었든 확정 대신 `TICKET_CANCELLED`를 보낸다.
- 확인 중이던 결제가 실패했을 때 다시 결제할 수 있으면 재결제를, 좌석이 반환됐거나 회차가 취소됐으면 예매가 되지 않았음을 안내한다.
- 결제하지 않아 좌석이 풀린 것과 상태를 바꾸지 못한 환불은 알리지 않는다. 같은 예약의 환불이 다시 거절되면 새로 알린다.

드롭 (#685). 모두 주문 내역(`/me/orders`)으로 이동한다. `target_type`은 `ORDER`, `target_id`는 주문 ID다. 점유 ID는 `drop_reservations.id`다.

| type | 사건 | `event_key` |
|---|---|---|
| `DROP_CANCELLED` | 판매 취소(드롭 삭제) | `DROP_CANCELLED:<점유 ID>` |
| `DROP_REFUNDED` | 환불 완료 | `DROP_REFUNDED:<점유 ID>` |
| `DROP_REFUND_REJECTED` | 환불 거절, 확인 필요 | `DROP_REFUND_REJECTED:<점유 ID>:<거절 시각 epoch 마이크로초>` |
| `DROP_PAYMENT_CONFIRMED` | 확인 중이던 결제가 확정 | `DROP_PAYMENT_CONFIRMED:<결제 ID>` |
| `DROP_PAYMENT_FAILED` | 확인 중이던 결제가 실패 | `DROP_PAYMENT_FAILED:<결제 ID>` |
| `DROP_PAYMENT_REFUNDED` | 확정하지 못한 결제의 자동 환불(보상 취소) 완료 | `DROP_PAYMENT_REFUNDED:<점유 ID>` |

- 판매 취소는 커밋 뒤 알림 스레드가 결제 완료(`CONFIRMED`) 점유를 나눠 읽어 보낸다. 주문이 환불 진행 중(`REFUND_PENDING`)이거나 이미 환불됐으면 뺀다. 환불 확인 필요(`REFUND_REVIEW`)인 주문은 00:30 환불 대상이므로 함께 보낸다.
- 확인 중이던 결제의 결과를 알릴 때 드롭이 이미 취소됐으면, 확정은 `DROP_CANCELLED`로 바꿔 보내고 실패는 재결제 대신 판매 취소로 구매가 완료되지 않았음을 안내한다. 기한이 지나 점유가 풀린 실패도 재결제를 안내하지 않는다. 판정은 알림 스레드가 하므로 결제 트랜잭션에 조회를 더하지 않는다.
- 취소와 거의 동시에 바로 승인된 구매는 취소 알림을 받지 못할 수 있다. 취소된 드롭의 환불 완료 알림은 판매 취소로 환불했다고 안내한다.
- 결제하지 않아 점유가 풀린 것과 상태를 바꾸지 못한 환불은 알리지 않는다.

## 3. 규칙

| 항목 | 결정 |
|---|---|
| 중복 | 같은 회원·같은 `event_key`는 한 번만 저장한다 |
| 추월 묶기 | 같은 경매의 안 읽은 추월 알림이 있으면 새로 만들지 않고 최신 내용으로 바꾼다. 읽은 뒤의 추월은 새 알림이다. 더 오래된 사건으로 덮어쓰지 않는다. 사건 시각이 같으면 입찰 ID가 큰 쪽이 최신이다 |
| 읽음 | 알림함에서 항목을 누르거나 "모두 읽음"을 누를 때. 되돌리지 않는다 |
| 보관 | 생긴 지 90일이 지나면 읽음과 상관없이 지운다. 매일 03:00(KST) |
| 유실 | 허용한다. 알림 실패가 입찰, 낙찰, 추첨, 결제, 환불을 되돌리지 않는다 |
| 여러 명에게 보내기 | 한 사건의 받는 사람이 여러 명이면 **대기열에는 작업 하나만** 넣고 그 작업이 한 명씩 차례로 저장한다. 받는 사람을 DB에서 찾아야 하면 같은 작업 안에서 나눠 읽는다. 한 명의 저장이 실패해도 다음 사람을 계속 저장하고, 실패한 사람마다 로그와 메트릭을 남긴다. 대기열이 차서 작업을 버리면 받는 사람 수만큼 센다 |

## 4. 화면

```text
오른쪽 위 알림 버튼 (안 읽은 개수)
  → 작은 목록 (최근 5개)
      → 항목을 누르면 알림함 페이지
          → 항목을 누르면 읽음 처리하고 대상 화면으로 이동
```

모르는 `targetType`은 읽음 처리만 하고 이동하지 않는다.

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

`INSERT ... ON DUPLICATE KEY UPDATE`는 쓰지 않는다. 보조 UNIQUE에 간격 잠금을 잡아 **서로 다른 회원**의 저장끼리 교착했다 (#626 검토, 회원 8명 동시 저장·읽음 20회에서 13건 실패). "모두 읽음"은 대상 ID를 잠금 없이 고른 뒤 PK로만 바꾼다. 회원과 ID 범위 조건으로 바로 UPDATE하면 MySQL이 회원 인덱스와 PK를 함께 쓰며(index merge) 다음 번호 회원의 행까지 잠가 교착한다 (#683 CI에서 발견, 같은 조건 800회 중 3회 재현, 수정 뒤 1,000회 0건). `UNIQUE`는 마지막 방어다.

시각은 UTC `LocalDateTime`으로 저장한다. `Timestamp`는 서버 시간대로 저장돼 KST 로컬에서 9시간 어긋난다.

## 6. 관측

- `notification.saved{type}`, `notification.failure{stage}` (`stage` = `rejected` 대기열 초과, `save` 저장 실패, `cleanup` 삭제 실패), 저장 대기열 길이 `notification.queue.length`. 중복이거나 지난 사건이라 바꾸지 않았으면 `saved`를 올리지 않는다
- 결과 수와 알림 수를 비교하는 누락 확인 쿼리(`backend/src/test/resources/harness/notification-missing-events.sql`)를 둔다. 낙찰·판매·유찰·크레딧 환불과 팬미팅 당첨·승격·만료·환불, 티켓팅 취소(아직 확정 상태인 예약)·환불 완료, 드롭 취소(취소 전에 확정됐고 아직 환불 전인 구매)·환불 완료를 센다. 티켓팅과 드롭의 환불 거절, 확인 중 결제의 결과, 보상 취소는 세지 않는다. 팬미팅의 확인 중 결제 확정·실패는 확인 중이었던 기록이 남지 않아 셀 수 없다. 실행 전에 `@notification_enabled_at`에 기능 배포 시각(UTC)을 넣는다. 추월은 묶여서 수를 비교할 수 없으므로 실패 메트릭으로 본다. 쿼리가 세지 못하는 유실도 있다 (서버가 커밋 직후 종료된 추월 알림)

## 7. 부하

운영 환경 부하는 측정하지 않았다. 아래 두 줄은 예측이다.

- 알림 저장: 수락된 입찰에만 생긴다. 2026-11-27 몰림(8,000~10,000건)에서 수락은 3~8건이었다. 입찰이 계속 수락되는 조건에서는 늘어나므로 도입 뒤 측정한다
- 안 읽은 개수 조회: 8,000명이 모두 일반 화면에 있으면 초당 약 133건이다. 1건에 CPU 1~2ms라고 가정하면 서버 1대(2 vCPU)의 약 7~13%다

한 번에 많은 알림 (2026-12-01, 개발 PC와 테스트 컨테이너 MySQL, 3회). 구매자 5,000명 드롭 취소, 3,000명 묶음 저장, 50ms마다 개별 알림 600건을 함께 실행했다. 운영 값이 아니다.

| 확인 | 결과 |
|---|---|
| 저장 | 8,600건 모두 저장. 저장 실패와 대기열 거절 0 |
| 판매 취소 API 서비스 호출 | 10~12ms. 알림 저장을 기다리지 않는다 |
| 저장에 걸린 시간 | 드롭 취소 5,000명 약 24초(2회), 묶음 3,000명 약 10초(2회) |
| 개별 알림의 대기 | 묶음 작업 2개가 스레드 2개를 모두 쓰는 동안 최대 약 10초. 한 작업이 끝난 뒤에는 밀리지 않아 전체 중앙값 6ms |

- 묶음 작업이 동시에 2개 이상이면 다른 알림은 먼저 끝나는 묶음을 기다린다. 그동안 개별 알림이 1,000건 넘게 쌓이면 넘친 것은 버려진다. 지금은 화면이 60초마다 조회하므로 그대로 둔다. `notification.queue.length`가 계속 높거나 `notification.failure{stage=rejected}`가 생기면 스레드 수나 묶음 전용 스레드를 검토한다.
- 드롭 구매자 조회는 점유 PK 순서로 읽는다 (EXPLAIN `range PRIMARY`, 파일 정렬 없음). 다른 드롭의 점유가 많이 섞이면 건너뛰는 행이 늘지만, 한 번의 취소에서 테이블을 대체로 한 번 읽는 정도다.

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
| 팬미팅 사건별 알림과 알림이 없어야 하는 경우, 롤백, 저장 실패, 누락 쿼리 | `FanMeetingNotificationTest` |
| 티켓팅 사건별 알림과 알림이 없어야 하는 경우, 롤백, 저장 실패, 누락 쿼리 | `TicketCheckoutServiceTest` |
| 예매자가 대기열보다 많은 취소, 공연 조회 실패 뒤 재시도 | `TicketNotificationListenerTest` |
| 드롭 사건별 알림과 알림이 없어야 하는 경우, 롤백, 저장 실패, 누락 쿼리 | `DropPaymentLifecycleIntegrationTest`, `DropCancelRefundIntegrationTest` |
| 구매자가 대기열보다 많은 드롭 취소, 상품 조회 실패 뒤 재시도, 환불 중 제외 | `DropNotificationListenerTest` |
| 당첨자가 대기열보다 많아도 전원 저장 | `FanMeetingNotificationBatchTest` |
| 대기열 초과, 여러 명 저장 중 일부 실패, 나눠 읽기 | `NotificationDispatcherTest` |
| 권한, 정렬, 페이지 | `NotificationApiTest` |
| 90일 경계와 묶음 삭제 | `NotificationCleanupTest` |

전체 확인 (2026-12-01, #686, dev `b468500`, 개발 PC):

| 확인 | 결과 |
|---|---|
| 백엔드 전체 빌드 (`./gradlew build`) | 1,959개 통과, 실패·건너뜀 0 |
| 프론트 `npx tsc --noEmit`, `npm run build` | 통과 |
| 저장 동시성·대량·드롭 결제 테스트 20회 반복 | 20회 통과 |
| 버그 주입 (팬미팅 17, 티켓팅 24, 드롭 26, 경매·크레딧·공통 12) | 79개 중 77개 감지 |

잡지 못한 2개는 저장과 "모두 읽음"의 격리 수준을 REPEATABLE READ로 되돌린 것이다. 둘 다 잠금 안에서 PK로만 바꾸므로 지금은 테스트 결과가 같은 방어 설정이다. "모두 읽음"은 #683에서 PK로만 바꾸게 하기 전에는 잡혔다. 드롭 26개는 #685 검토에서 했고 처음 못 잡은 3개는 테스트를 보강해 잡았다. 운영 환경 부하 테스트는 하지 않았다.

## 결제 운영 확인 알림 (2026-12-03)

- `type=PAYMENT_OPERATION_REVIEW`, `event_key=PAYMENT_REVIEW:<결제 ID>`, `target_type=PAYMENT_OPERATION_REVIEW`, `target_id=결제 ID`.
- 최초 운영 확인 등록 커밋 뒤 활성 ADMIN만 받는다. 회원 모듈의 공개 조회로 수신자 ID를 100명씩 읽고 기존 `submitPaged`와 `NotificationWriter`로 저장한다. 일반 회원·주최자·탈퇴 관리자는 제외한다.
- 본문에 결제 ID, 도메인 및 대상 ID를 표시한다. 알림함과 상단 알림 종에서 항목 선택 시 읽음 처리하고 `/admin/payment-reviews`로 이동한다. 읽음 처리 실패에도 이동한다. 운영 콘솔의 마지막 관리자 전용 메뉴에서 같은 화면을 열 수 있다. 화면은 `/api/admin/payments/operation-reviews`를 호출하며 미해결만 표시한다.
- 해결 시 추가 알림은 없다. 롤백·중복 등록은 새 알림을 요청하지 않고, 이벤트 중복 전달에도 기존 수신자별 사건 키 UNIQUE로 한 건만 저장한다.
- 수신자 0명은 ERROR 및 `payment.operation_review.notification.failure{reason=no_admin}`으로 기록한다. 수신자 조회·저장·대기열 실패는 기존 로그·메트릭만 남기고 재시도하지 않는다. 커밋 후 서버 종료에 따른 유실 가능성은 ADR-0013과 같다.
