# Drop 이벤트 계약

> 관련 코드: `backend/src/main/java/com/restless/drop/application/` 의 `DropCancelledEvent`, `DropReservationResultEvent`, `DropNotificationListener`
>
> 마지막 확인: 2026-12-02 (#685, 위 이벤트 클래스와 발행 코드와 대조)

- 상태: 알림용 이벤트 2종은 IMPLEMENTED (#685). 주문 이벤트는 PROPOSED 후보로 남고 코드에 없다. 이벤트 소유권은 공통 Order와 Drop이 협의한다.
- 처리 방식: [ADR-0001](../../decisions/0001-event-handling.md). 받는 쪽은 모두 `@TransactionalEventListener(phase = AFTER_COMMIT)` 이다.

## 구현된 이벤트 (알림용, #685)

| 이벤트 | 발행 | 받는 쪽 |
|---|---|---|
| `DropCancelledEvent(dropId, cancelledAt)` | 드롭 삭제 트랜잭션(`DropAdminService.cancelAsOrganizer`) | 드롭 알림 리스너. 커밋 뒤 구매자를 나눠 읽어, 주문이 PAID 또는 REFUND_REVIEW 인 구매자에게 `DROP_CANCELLED` 알림을 저장한다 |
| `DropReservationResultEvent(result, reservationId, dropId, orderId, userId, paymentId, retryable, occurredAt)` | 결제와 환불 결과 반영 트랜잭션(`DropPaymentResultHandler`). `result` 는 `REFUNDED`, `REFUND_REJECTED`, `PAYMENT_CONFIRMED`, `PAYMENT_FAILED`, `PAYMENT_REFUNDED` | 드롭 알림 리스너. `DROP_<result>` 알림을 저장한다. 삭제된 드롭의 `PAYMENT_CONFIRMED` 는 `DROP_CANCELLED` 알림으로 바꾼다 |

`DropReservationResultEvent` 의 발행 조건:

| result | 발행 조건 |
|---|---|
| `PAYMENT_CONFIRMED` | 확인 중(RECONCILING)이던 결제가 승인으로 확정될 때만. 바로 승인된 TX3 은 발행하지 않는다 |
| `PAYMENT_FAILED` | 확인 중(RECONCILING)이던 결제가 실패로 확정될 때만. 다시 결제할 수 있으면 `retryable` 이 true |
| `REFUNDED` | 손님 환불(TX5) 완료로 점유가 RESTORED 가 될 때 |
| `REFUND_REJECTED` | 손님 환불이 거절돼 주문이 REFUND_PENDING 에서 REFUND_REVIEW 로 바뀔 때 |
| `PAYMENT_REFUNDED` | 보상 환불 완료로 점유가 RELEASED 가 될 때 |

핵심 거래 상태(재고, 점유, 주문, 결제)는 이벤트 리스너에 맡기지 않는다. 위 이벤트는 같은 트랜잭션 안에서 상태를 커밋한 뒤 알림만 만든다.

## 주문 이벤트 후보 (미구현)

| 이벤트 | 발행 시점 |
|---|---|
| `OrderPaidEvent` 또는 `DropPurchaseConfirmedEvent` | TX3 커밋 후 |
| `OrderRefundedEvent` 또는 `DropPurchaseRefundedEvent` | TX5 커밋 후 |

## 후속 작업 후보

어떤 작업을 실제로 구현할지는 팀 확인이 필요하다. 구매 완료 알림은 위 주문 이벤트가 없어 아직 만들지 않았다.

| 작업 | 원본 데이터로 복구 가능 | 처리 |
|---|---|---|
| 구매 완료 알림 | 불가 | AFTER_COMMIT 리스너, 알림 테이블에 저장 |
| 판매 통계 | 가능 | 이벤트로 누적하지 않고 주문 테이블에서 계산 |
| 상품 인기도 | 가능 | 이벤트로 누적하지 않고 주문 테이블에서 계산 |
