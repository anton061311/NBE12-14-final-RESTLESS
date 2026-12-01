# Auction 불변식

> 관련 코드: `backend/src/main/java/com/restless/auction/domain/`, `backend/src/main/java/com/restless/credit/domain/`, `backend/src/main/resources/db/migration/V*__auction_*.sql`, `backend/src/test/resources/harness/auction-invariants.sql`
>
> 마지막 확인: 2026-11-21 (#316 크레딧 충전 INV-AU-16·17 추가), 2026-11-30 (INV-AU-18 #622, INV-AU-19 #623, INV-AU-20 #624, INV-AU-21 #625), 2026-12-01 (#627 전체 테스트 대조)

동시 요청이나 재시도가 있어도 반드시 지켜야 하는 조건이다. 단위, 통합, 동시성 테스트의 기준이며, 테스트 이름이나 주석에 `INV-AU-xx`를 붙여 추적한다.

INV-AU-01 ~ 13은 원본([design.md](design.md) 8절)이고, 14 ~ 15는 크레딧 장부를 검증하려고, 16 ~ 17은 PG 충전(#316, [policy.md](policy.md) 7.1절)을 검증하려고 추가했다.

| ID | 불변식 | 지키는 방법 |
|---|---|---|
| INV-AU-01 | 경매당 현재 최고 입찰은 최대 하나다 | 입찰은 경매 행 `FOR UPDATE` 안에서 처리한다. 최고 입찰 = 그 경매의 가장 큰 `bid_sequence`. `UNIQUE(auction_id, bid_sequence)` |
| INV-AU-02 | 경매당 결과는 최대 하나이고, 낙찰자는 최대 한 명이다 | `auction_results` PK = `auction_id`, `UNIQUE(winning_bid_id)`. 종료는 경매 행 잠금 뒤 상태를 다시 확인한다 |
| INV-AU-03 | 입찰 금액은 가격 조건을 충족한다 (첫 입찰은 시작가 이상, 이후는 최고가 + 최소 인상액 이상) | 경매 행 잠금 안에서 검증한다 |
| INV-AU-04 | 판매자는 자기 경매에 입찰할 수 없다 | 잠금 안에서 검증한다 |
| INV-AU-05 | 현재 최고 입찰자는 자기 최고가를 갱신할 수 없다 | 잠금 안에서 검증한다 |
| INV-AU-06 | 사용 가능 크레딧은 음수가 될 수 없다 | 지갑 행 `FOR UPDATE` 안에서 검증한다. DB CHECK `reserved_amount <= balance_amount` |
| INV-AU-07 | 진행 중인 경매의 최고 입찰 금액은 확보돼 있다 | 입찰 저장과 확보를 한 트랜잭션에서 한다. 최고 입찰마다 `HELD` 확보가 정확히 1건 있다 |
| INV-AU-08 | 추월된 입찰의 확보는 해제돼 있다 | 새 입찰 수락과 이전 확보 해제를 한 트랜잭션에서 한다 |
| INV-AU-09 | 화면 이탈이나 연결 끊김으로 입찰이 무효화되지 않는다 | 입찰과 확보는 연결 상태를 참조하지 않는다. SSE는 읽기 전용이다 |
| INV-AU-10 | 연장으로 종료 시각이 앞당겨지지 않는다 | `ends_at = max(ends_at, 수락 시각 + 연장 시간)`. DB CHECK `base_ends_at <= ends_at` |
| INV-AU-11 | 종료 시각 이후의 입찰은 수락되지 않는다 | 입찰은 잠금 안에서 `지금 < ends_at`을 확인한다. 종료는 같은 잠금을 잡고 `ends_at <= 지금`을 다시 확인한다 |
| INV-AU-12 | 같은 요청은 중복 반영되지 않는다 (입찰, 확보, 차감, 연장, 충전 주문, 충전 지급) | 입찰 `UNIQUE(bidder_user_id, request_key)`, 크레딧 내역 `UNIQUE(operation_key)`, 확보 `UNIQUE(auction_bid_id)`, 결과 PK, 충전 주문 `UNIQUE(user_id, request_key)`·`UNIQUE(paid_payment_id)`, 충전 지급 내역 `operation_key = CHARGE:<충전 주문 ID>` |
| INV-AU-13 | 낙찰 결과와 크레딧 차감은 함께 반영된다 | 결과 저장, 확보 `CAPTURED`, 지갑 차감을 한 트랜잭션에서 한다 |
| INV-AU-14 | 지갑의 `reserved_amount` = 그 지갑의 `HELD` 확보 금액 합계 | 확보·해제·차감 때 지갑과 확보를 같은 트랜잭션에서 바꾼다 |
| INV-AU-15 | 지갑의 `balance_amount`, `reserved_amount` = 그 지갑의 `credit_transactions` 변화량 합계 | 지갑을 바꿀 때마다 내역을 같은 트랜잭션에서 한 건 기록한다 |
| INV-AU-16 | `PAID`, `REFUND_PENDING`, `REFUNDED` 충전 주문마다 `CHARGE` 내역이 정확히 1건이고, 금액이 같고, 그 주문 회원의 지갑이다. `READY` 충전 주문에는 `CHARGE` 내역이 없고, 충전 주문 없는 `CHARGE` 내역도 없다 | 충전 주문 행을 잠근 뒤 `READY`일 때만 지갑 지급·내역·`PAID`를 한 트랜잭션에서 한다. 실패·불명확은 아무것도 바꾸지 않는다 |
| INV-AU-17 | 결제된 충전 주문의 `paid_payment_id`는 그 충전 주문의 `CREDIT_CHARGE` 결제이고, 같은 회원·같은 금액이며 결제 상태는 [state-machines.md](state-machines.md) 5.1절 표와 맞는다 | 결제 모듈이 승인을 확인한 뒤 결과 처리기를 부르고, 처리기는 승인 금액이 충전 금액과 다르면 거절한다 |
| INV-AU-18 | 배포 뒤 낙찰(`SOLD`)마다 판매자 지갑에 낙찰 금액과 같은 `SALE` 내역이 정확히 1건이고, 유찰에는 없다 | 차감·지급·결과를 한 트랜잭션에서 한다. `operation_key` UNIQUE. `auction_results.seller_credited_amount`에 지급액을 남긴다 (배포 전 낙찰은 NULL이라 검사하지 않는다) |
| INV-AU-19 | 충전 주문의 `REFUND`·`REFUND_REVERT` 합계는 `PAID`면 0, `REFUND_PENDING`·`REFUNDED`면 −충전 금액이다 | 충전 주문 행과 지갑 행을 잠근 뒤 상태와 내역을 함께 바꾼다 |
| INV-AU-20 | 출금 행마다 같은 금액의 `WITHDRAW` 내역이 정확히 1건이고, 반대도 같다 | `credit_withdrawals` `UNIQUE(user_id, request_key)`, `operation_key` UNIQUE, 한 트랜잭션 |
| INV-AU-21 | 크레딧 소멸은 탈퇴와 함께 반영된다. 묶인 크레딧이 있으면 탈퇴하지 못한다 | 같은 트랜잭션에서 지갑 행을 잠그고 `reserved_amount = 0`을 다시 확인한다 |

INV-AU-06, 14, 15는 새 내역(`SALE`, `REFUND`, `REFUND_REVERT`, `WITHDRAW`, `FORFEIT`)에도 그대로 적용한다.

## 확인 방법

| 불변식 | 확인 방법 |
|---|---|
| INV-AU-01, 03, 04, 05 | 동시 입찰 테스트: 같은 금액 N건 동시 요청 시 1건만 수락, 판매자·최고 입찰자·금액 부족 요청은 거절되고 아무것도 저장되지 않음 |
| INV-AU-02 | 종료를 동시에 여러 번 실행해도 결과 행 1건. 결과 행 직접 중복 INSERT가 PK에서 거부됨 |
| INV-AU-06 | 한 회원이 여러 경매에 동시 입찰해 사용 가능액을 넘기는 테스트. `reserved > balance` 직접 UPDATE가 CHECK에서 거부됨 |
| INV-AU-07, 08, 14, 15, 16 | 불변식 SQL (아래 절) |
| INV-AU-09 | SSE 연결을 끊은 뒤에도 입찰·확보가 그대로인지 확인 (`AuctionStreamTest`) |
| INV-AU-10, 11 | 종료 직전 입찰과 종료 스케줄러 경합 테스트. `ends_at`이 줄어들지 않고, `ends_at` 이후 `accepted_at`인 입찰이 없음 |
| INV-AU-12 | 같은 키 동시 재전송 시 입찰·확보·내역·연장이 1번씩만 반영 |
| INV-AU-16 | 같은 결제 승인 두 번·동시 확정·재확인 작업 확정에도 지급 1번, 지급 중 DB 오류면 지갑·충전 주문·결제가 함께 롤백 (`CreditChargeApiTest`, `CreditChargeHandlerTest`, `CreditChargeFailureTest`) |
| INV-AU-17 | 결제 흐름 테스트에서 `assertPaidBy`로 결제 행과 대조. 처리기 직접 호출 테스트는 가짜 결제 ID를 쓰므로 SQL 블록에 넣지 않았다 |
| INV-AU-18 | 지급 중 실패하면 차감·결과·종료가 함께 롤백 (`AuctionCloseFailureTest`), 중복·동시 종료에 지급 1번, 확보 금액 불일치 롤백, 판매자 지갑 ID가 앞일 때와 뒤일 때의 동시 종료·입찰 (`AuctionCloseServiceTest`), 컬럼 CHECK (`AuctionSchemaConstraintTest`) |
| INV-AU-19 | 환불 성공·거절 뒤 재시도·결과 불명확·사용 가능액 경계·같은 충전과 두 충전의 동시 환불, 환불과 입찰·종료 경합 (`CreditChargeRefundTest`), 중간 DB 오류 복구·묶인 크레딧·판매 대금 (`CreditRefundRecoveryTest`), 바깥 롤백 (`CreditWalletServiceTest`), 통지 중복·불일치 (`CreditChargeHandlerTest`) |
| INV-AU-20 | 같은 키 동시 요청, 다른 키 동시 요청, 여러 회원 동시 출금, 출금과 입찰 경합 (`CreditWithdrawalApiTest`), 내역 저장 실패 롤백 (`CreditWithdrawalFailureTest`) |
| INV-AU-21 | 차단 조건별 탈퇴, 소멸 1건, Guard의 지갑 잠금, 탈퇴와 입찰 경합 (`CreditWithdrawalGuardTest`), 소멸 실패 시 탈퇴·토큰까지 롤백 (`CreditForfeitFailureTest`) |
| INV-AU-13 | 차감 뒤 결과 저장에서 예외를 넣어 차감·결과·종료가 함께 롤백되고, 다시 종료하면 한 번만 차감되는지 확인 (`AuctionCloseFailureTest.차감_뒤_결과_저장에서_실패하면_차감까지_함께_롤백되고_다시_종료하면_한_번만_차감된다_INV_AU_13`). 정상 종료 뒤에는 `SOLD` 결과의 낙찰 입찰이 마지막 입찰이고 그 확보가 `CAPTURED`인지 `AuctionFixtures.assertInvariants`가 확인한다 |

## 불변식 SQL

쿼리는 [`backend/src/test/resources/harness/auction-invariants.sql`](../../../backend/src/test/resources/harness/auction-invariants.sql) 한 곳에만 둔다. 쿼리마다 불변식을 어긴 행의 ID를 돌려주고, 0행이면 지켜진 것이다.

| 블록 | 확인하는 것 |
|---|---|
| INV-AU-07, 08 | 최고 입찰만 `HELD`이고, 추월된 입찰의 확보는 해제돼 있다 |
| INV-AU-14, 15 | 지갑의 묶인 금액 = `HELD` 합계, 지갑 금액 = 내역 합계 |
| INV-AU-03 | 다음 입찰은 이전 입찰 + 최소 인상액 이상 |
| INV-AU-11 | 종료된 경매에 종료 시각 이후 수락된 입찰이 없다 |
| INV-AU-13 | `SOLD`는 마지막 입찰이고 그 확보는 `CAPTURED` |
| INV-AU-16 | `PAID` 충전 주문과 `CHARGE` 내역이 1:1이고 금액·회원이 같다 |
| INV-AU-18 | `seller_credited_amount`가 있는 낙찰과 `SALE` 내역이 1:1이고 금액·판매자가 같다 |
| INV-AU-19 | 충전 주문 상태와 `REFUND`·`REFUND_REVERT` 합계, 시도 번호, 지갑 주인이 맞는다 |
| INV-AU-20 | 출금 행과 `WITHDRAW` 내역이 1:1이고 금액·지갑 주인이 같다 |
| INV-AU-21 | 탈퇴 회원 지갑에 묶인 크레딧이 없다. `FORFEIT`은 탈퇴 회원 지갑에만 최대 1건이다 |
| 상태 조합 ([state-machines.md](state-machines.md) 6절) | `CLOSED`와 결과 행은 함께 있다, 종료된 경매에 `HELD`가 없다, `UNSOLD`에는 입찰이 없다 |

- **테스트:** 데이터를 바꾸는 경매 테스트는 끝에 `AuctionFixtures.assertInvariants()`로 모든 블록을 실행한다.
- **부하 테스트 뒤 점검:** 같은 파일을 MySQL에서 그대로 실행해 모든 쿼리가 0행인지 본다.
- 불변식을 추가하면 `-- name: <이름>` 블록을 하나 더 붙인다. 테스트는 자동으로 새 블록도 실행한다.

## AGENTS.md 핵심 불변식과의 관계

- "Auction closing must produce at most one winner." → INV-AU-02
- "Duplicate purchase requests must not create duplicate orders." → INV-AU-12

## 스키마 보강 항목 (반영됨)

아래 제약은 처음 머지된 마이그레이션(`V20261111_1030`, `V20261111_1040`)에 없어서 `V20261112_1045__auction_alter_tables.sql`로 추가했다. 위반하면 DB가 거부하는지는 `AuctionSchemaConstraintTest`가 확인한다.

| 제약 | 관련 불변식 |
|---|---|
| `credit_wallets` CHECK `reserved_amount <= balance_amount` | INV-AU-06 |
| `auction_bids` UNIQUE를 `(request_key)`에서 `(bidder_user_id, request_key)`로 변경 | INV-AU-12 |
| `auction_results.winning_bid_id` NULL 허용, `result_type` 추가, `SOLD`면 입찰 있음·`UNSOLD`면 없음 CHECK | INV-AU-02 |
| `auctions` `extension_duration_seconds` CHECK 30 ~ 300 | 정책 4절 |
| `auctions.status`, `credit_holds.status`, `credit_transactions.transaction_type`, `auction_results.result_type` 값 CHECK | 상태 오기입 방지 |
| `auctions` 인덱스 `(status, starts_at)`, `(status, ends_at)` | 스케줄러 조회 |

충전(#316)은 `V20261121_0900__auction_add_credit_charges.sql`로 추가했다.

| 제약 | 관련 불변식 |
|---|---|
| `credit_charges` UNIQUE `(user_id, request_key)`, UNIQUE `(paid_payment_id)` | INV-AU-12 |
| `credit_charges` 금액 CHECK 1,000 ~ 1,000,000, 1,000 단위 | 정책 7.1절 |
| `credit_charges` 상태 CHECK: `READY`면 지급 결제·시각 없음, 그 밖에는 둘 다 있음. `REFUND_PENDING`, `REFUNDED`면 `refund_attempt` 1 이상 | INV-AU-16, 19 |
| `credit_withdrawals` `UNIQUE(user_id, request_key)`, 금액 1,000 이상 CHECK | INV-AU-20 |
| `auction_results.seller_credited_amount` CHECK: 값이 있으면 `SOLD`이고 1 이상 | INV-AU-18 |
| `credit_transactions.transaction_type`에 `CHARGE`, `payments.payable_type`에 `CREDIT_CHARGE` 추가 | 상태 오기입 방지 |

보강하지 않은 차이: `ck_auctions_prices`는 `starting_price_amount >= 0`이라 정책(시작가 1 이상, policy.md 4절)보다 느슨하다. 1 이상은 요청 검증과 `Auction` 생성에서 막는다.
