# 이벤트 계약

> 마지막 확인: 2026-11-30 (#626, `backend/src/main/java`의 이벤트 클래스와 대조)

서버 안에서 한 모듈이 "일어난 일"을 알리면 다른 모듈이 받아 후속 작업을 하는 약속이다. HTTP API와 달리 프론트는 보지 않는다.

처리 방식은 [ADR-0001](../../decisions/0001-event-handling.md)을 따른다.
- Spring 애플리케이션 이벤트를 쓰고, 후속 작업은 커밋 뒤(`@TransactionalEventListener(phase = AFTER_COMMIT)`)에 한다.
- 재고, 주문, 결제 같은 핵심 상태는 이벤트에 맡기지 않는다. 같은 트랜잭션에서 직접 커밋한다.
- 결제 결과는 이벤트가 아니라 결제 모듈이 도메인 Handler를 직접 부른다 ([ADR-0003](../../decisions/0003-payment-module-boundary.md)).
- Outbox, Kafka는 쓰지 않는다.

## 코드에 있는 이벤트

| 이벤트 | 발행 | 받는 쪽 | 문서 |
|---|---|---|---|
| `MemberWithdrawnEvent(userId)` | 회원 탈퇴 트랜잭션 | 인증: 그 회원의 Refresh Token 폐기 | [auth.md 탈퇴](../api/auth.md#탈퇴) |
| `AuctionChangedEvent(auctionId, revision)` | 입찰, 시작, 종료, 수정, 삭제 커밋 뒤 | 경매 실시간 스트림(SSE) 전송. 경매 모듈 안에서만 씀 | [경매 transactions.md](../../domains/auction/transactions.md) |

## 알림용 이벤트 (구현, #626)

| 이벤트 | 발행 | 받는 쪽 |
|---|---|---|
| `BidOutbidEvent(auctionId, outbidBidId, userId, currentAmount, occurredAt)` | 입찰 트랜잭션, 이전 최고 입찰자가 있을 때 | 경매 알림 리스너 |
| `AuctionSettledEvent(auctionId, sellerUserId, winnerUserId, amount, occurredAt)` | 종료 트랜잭션. 유찰이면 낙찰자와 금액이 null | 경매 알림 리스너 |
| `CreditRefundResultEvent(userId, chargeId, attempt, amount, completed, occurredAt)` | 환불 완료·거절 확정 트랜잭션 | 크레딧 알림 리스너 |
| `FanMeetingOrderResultEvent(result, eventId, orderId, userId, paymentId, occurredAt)` (#683) | 팬미팅 주문 만료·확인 중 결제의 확정·실패·환불 완료 트랜잭션. `result`는 `EXPIRED`, `PAYMENT_CONFIRMED`, `PAYMENT_FAILED`, `REFUNDED` | 팬미팅 알림 리스너 |

티켓팅 (#684):

| 이벤트 | 발행 | 받는 쪽 |
|---|---|---|
| `TicketPerformanceCancelledEvent(performanceId, cancelledAt, recipients)` | 주최 측 취소 트랜잭션. 회차마다 하나. `recipients`는 이번에 처음 취소된 예약의 예약 ID, 회원, 환불 확인 필요 여부. 비어 있으면 발행하지 않는다 | 티켓팅 알림 리스너 |
| `TicketReservationResultEvent(result, reservationId, performanceId, orderId, userId, paymentId, retryable, occurredAt)` | 결제·환불 결과 반영 트랜잭션. `result`는 `CANCELLED`, `REFUNDED`, `REFUND_REJECTED`, `PAYMENT_CONFIRMED`, `PAYMENT_FAILED`, `PAYMENT_REFUNDED` | 티켓팅 알림 리스너 |

드롭 (#685):

| 이벤트 | 발행 | 받는 쪽 |
|---|---|---|
| `DropCancelledEvent(dropId, cancelledAt)` | 드롭 삭제 트랜잭션 | 드롭 알림 리스너. 커밋 뒤 구매자를 나눠 읽는다 |
| `DropReservationResultEvent(result, reservationId, dropId, orderId, userId, paymentId, retryable, occurredAt)` | 결제·환불 결과 반영 트랜잭션. `result`는 `REFUNDED`, `REFUND_REJECTED`, `PAYMENT_CONFIRMED`, `PAYMENT_FAILED`, `PAYMENT_REFUNDED` | 드롭 알림 리스너 |

팬미팅 당첨·승격은 이벤트 대신 커밋 뒤 부르는 `NotificationRequestPort`를 쓴다 ([팬미팅 transactions.md](../../domains/fanmeeting/transactions.md) 11절).

알림 리스너는 커밋 뒤에 전용 스레드로 넘긴다 ([ADR-0013](../../decisions/0013-notification.md)).

`MemberWithdrawnEvent`는 드롭도 받는다. 탈퇴 트랜잭션 안에서 에이전트 위임을 배송지와 함께 지운다 ([drop.md](../api/drop.md) D5).

`MemberWithdrawnEvent`는 크레딧도 받는다 (구현, #625). 탈퇴 트랜잭션 안에서 남은 크레딧을 소멸한다 ([transactions.md](../../domains/auction/transactions.md) TX-AU-9).

## 문서

| 문서 | 상태 |
|---|---|
| [drop.md](drop.md) | 주문 이벤트 후보. 코드에는 알림용 이벤트(#685)만 있다 |
| [fanmeeting.md](fanmeeting.md) | 초안. 발행 이벤트(2절)는 P2이고 아직 코드에 없다 |

다른 모듈이 받는 이벤트를 새로 만들면 이 표와 해당 도메인 문서에 추가한다.

## 결제 운영 확인 등록

`PaymentOperationReviewRegisteredEvent(paymentId, payableType, payableId, status, occurredAt)`는 공통 결제의 운영 확인 최초 등록과 같은 트랜잭션에서 발행한다. 수신자는 `PaymentOperationReviewNotificationListener`이고 AFTER_COMMIT에서 기존 알림 전용 실행기에 작업 하나를 넘긴다. 롤백 시 알림은 없다. 운영 확인 상태 변경은 리스너에 맡기지 않는다. 수신자는 활성 관리자이며 실제 저장은 수신자별 `PAYMENT_REVIEW:<paymentId>` 사건 키로 멱등 처리한다. 별도 재시도·해결 이벤트는 추가하지 않는다.
