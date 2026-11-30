# Auction 상태 머신

> 관련 코드: `backend/src/main/java/com/restless/auction/domain/`, `backend/src/main/java/com/restless/credit/domain/`, `backend/src/main/java/com/restless/auction/application/AuctionQueryService.java`
>
> 마지막 확인: 2026-11-21 (#316 충전 주문 상태와 내역 `CHARGE` 추가), 2026-11-30 (내역 `SALE` #622, 환불 #623, 출금 #624)

## 1. 경매 (`auctions.status`)

```text
SCHEDULED → OPEN → CLOSED
SCHEDULED → CLOSED      (스케줄러가 시작 처리를 하기 전에 종료 시각이 지난 경우)
SCHEDULED → (삭제)      (시작 전 삭제. 행이 사라진다)
```

| 전이 | 누가 | 조건 |
|---|---|---|
| 등록 → `SCHEDULED` | 주최자, ADMIN | 시작 시각이 등록 시점보다 뒤 |
| `SCHEDULED` → `OPEN` | 시작 스케줄러 | `starts_at <= 지금` |
| `OPEN` → `CLOSED` | 종료 스케줄러 | 경매 행 잠금 뒤 `ends_at <= 지금`을 다시 확인 |
| `SCHEDULED` → `CLOSED` | 종료 스케줄러 | 위와 같다. 종료 스케줄러는 `SCHEDULED`, `OPEN` 가운데 `ends_at <= 지금`인 경매를 고른다 |
| `SCHEDULED` → 삭제 | 주최자 본인, ADMIN | 잠금 뒤 `지금 < starts_at` |

- **입찰 가능 여부는 상태가 아니라 시각(`starts_at <= 지금 < ends_at`)으로 판단한다.** 스케줄러가 늦어도 마감 뒤 입찰은 거절된다.
- 그래서 `starts_at`이 지났지만 시작 스케줄러가 아직 `OPEN`으로 바꾸지 않은 사이에는 `SCHEDULED` 상태에서도 입찰이 수락된다. 이 경매가 `SCHEDULED`인 채로 종료되면 결과는 `SOLD`일 수도 있다.
- `CLOSED`가 되면 결과 행이 반드시 있다 (아래 3절).
- 1차에는 진행 중 취소(`CANCELLED`)가 없다.

## 2. 입찰 (저장하지 않고 계산)

`auction_bids`에는 상태 컬럼이 없다. 화면과 API의 입찰 상태는 아래 규칙으로 계산한다.

```text
HIGHEST → OUTBID      (다른 회원의 더 높은 입찰이 수락됨)
HIGHEST → WON         (최고 입찰인 채로 경매 종료)
```

| 상태 | 계산 규칙 |
|---|---|
| `HIGHEST` | 경매가 `CLOSED`가 아니고, 그 경매에서 `bid_sequence`가 가장 크다 |
| `OUTBID` | 그 경매에 `bid_sequence`가 더 큰 입찰이 있다 (확보는 `RELEASED`) |
| `WON` | `auction_results.winning_bid_id` = 이 입찰 |

같은 회원이 한 경매에 여러 번 입찰할 수 있다 (추월당한 뒤 다시 입찰). 내 입찰 조회(`GET /api/me/bids`)는 경매별로 내 마지막 입찰의 상태를 경매 상태와 함께 보여 준다. 종료된 경매에서 낙찰되지 못한 입찰은 `OUTBID`이며, 화면은 경매 상태 `CLOSED` + `OUTBID`를 "낙찰 실패"로 표시한다.

입찰 상태는 원본 명세(design.md 9절)의 세 가지(최고 입찰, 추월됨, 낙찰됨)만 쓴다. 입찰 상태 `WON`(이 입찰이 낙찰됨)과 경매 결과 `SOLD`(이 경매가 팔림)는 주어가 달라 이름을 구분한다.

## 3. 경매 결과 (`auction_results.result_type`)

| 값 | 뜻 | `winning_bid_id` |
|---|---|---|
| `SOLD` | 낙찰: 최고 입찰자가 낙찰받음 | 낙찰 입찰 ID (필수) |
| `UNSOLD` | 유찰: 입찰 없이 종료 | NULL |

결과는 경매가 `CLOSED`가 될 때 한 번만 만들어지고 바뀌지 않는다.

## 4. 크레딧 확보 (`credit_holds.status`)

```text
HELD → RELEASED       (해당 입찰이 추월됨)
HELD → CAPTURED       (해당 입찰이 낙찰됨, 보유액에서 차감)
```

`RELEASED`, `CAPTURED`는 끝 상태다. 입찰 하나에 확보는 최대 하나다 (`UNIQUE(auction_bid_id)`).

## 5. 크레딧 내역 (`credit_transactions.transaction_type`)

| 값 | 사건 | `balance_delta` | `reserved_delta` | `credit_hold_id` |
|---|---|---|---|---|
| `GRANT` | 과거 테스트용 지급, 시드 | + 금액 | 0 | NULL |
| `CHARGE` | PG 충전 승인 (`operation_key = CHARGE:<충전 주문 ID>`) | + 금액 | 0 | NULL |
| `HOLD` | 입찰 수락 | 0 | + 금액 | 확보 ID |
| `RELEASE` | 추월 | 0 | − 금액 | 확보 ID |
| `CAPTURE` | 낙찰 | − 금액 | − 금액 | 확보 ID |
| `SALE` | 낙찰 대금 지급, 판매자 지갑 (`operation_key = SALE:<경매 ID>`, #622) | + 금액 | 0 | NULL |
| `REFUND` | 충전 환불 요청 (`operation_key = REFUND:<충전 주문 ID>:<시도 번호>`, #623) | − 금액 | 0 | NULL |
| `REFUND_REVERT` | 환불 PG 최종 거절 (`operation_key = REFUND_REVERT:<충전 주문 ID>:<시도 번호>`, #623) | + 금액 | 0 | NULL |
| `WITHDRAW` | 모의 출금 (`operation_key = WITHDRAW:<출금 ID>`, #624) | − 금액 | 0 | NULL |

2차에서 추가한다 (DECIDED 2026-11-30, 미구현):

| 값 | 사건 | `balance_delta` | `reserved_delta` | `operation_key` |
|---|---|---|---|---|
| `FORFEIT` | 탈퇴로 소멸 | − 남은 보유액 | 0 | `FORFEIT:<지갑 ID>` |

모두 `credit_hold_id`는 NULL이다.

### 5.1 충전 주문 (`credit_charges.status`, #316)

```text
READY → PAID   (결제 승인 확인, 지급)
```

- 실패·결과 불명확·기한 경과는 상태를 바꾸지 않는다. 기한 안이면 같은 충전 주문으로 새 결제를 할 수 있다.
- `EXPIRED` 상태는 두지 않는다. 기한은 `expires_at`으로 판정한다.
- `PAID`면 `paid_payment_id`, `paid_at`이 있고 `CHARGE` 내역이 정확히 1건이다 (DB CHECK, INV-AU-16).

환불 (#623). 시도 번호는 `refund_attempt`이고 거절된 뒤 다시 요청하면 1 늘어난다:

```text
READY → PAID → REFUND_PENDING → REFUNDED
          ↑          │
          └──────────┘   (PG 최종 거절: 크레딧 복구)
```

| 상태 | 결제(`payments.status`) | 크레딧 |
|---|---|---|
| `PAID` | `APPROVED` | 지급됨 |
| `REFUND_PENDING` | `CANCEL_PENDING`, `CANCEL_UNKNOWN` | 차감됨 |
| `REFUNDED` | `CANCELLED` | 차감됨. 끝 상태 |

`PAID`, `REFUND_PENDING`, `REFUNDED`는 모두 `paid_payment_id`와 `paid_at`이 있다.

## 6. 상태 조합

| 경매 | 결과 | 최고 입찰의 확보 | 나머지 입찰의 확보 |
|---|---|---|---|
| `SCHEDULED` | 없음 | 입찰 없음, 또는 `HELD` (`starts_at`이 지나 입찰이 있으면, 1절) | 모두 `RELEASED` |
| `OPEN` | 없음 | `HELD` (입찰이 있으면) | 모두 `RELEASED` |
| `CLOSED` | `SOLD` | `CAPTURED` | 모두 `RELEASED` |
| `CLOSED` | `UNSOLD` | 입찰 없음 | 입찰 없음 |

이 표에 없는 조합은 버그다. 동시성 테스트 끝에 확인한다 ([invariants.md](invariants.md)).
