# Auction 도메인

담당자: 천종원

| 문서 | 내용 |
|---|---|
| [policy.md](policy.md) | 1차 범위, 권한, 등록·입찰·연장·크레딧·실시간 정책 |
| [invariants.md](invariants.md) | INV-AU-01 ~ 21, 확인 방법, 불변식 SQL 안내, 스키마 보강 항목 |
| [state-machines.md](state-machines.md) | 경매, 입찰(계산), 결과, 크레딧 확보·내역 상태 |
| [transactions.md](transactions.md) | 크레딧 지급, 입찰, 시작, 종료, 수정·삭제 트랜잭션과 장애 시나리오 |
| [phase1-review.md](phase1-review.md) | 1차 구현 평가: 원본 명세·목표 대조, 남은 일 |
| [mutants.md](mutants.md) | 테스트가 잡아야 하는 버그 목록과 넣어 보는 방법 |
| [load-test.md](load-test.md) | 부하 테스트: 인기 경매에 1초 1만 건 몰림과 관전 연결(AU-1~8), 기록 항목, 실행 순서, 측정 결과 |
| [design.md](design.md) | 담당자 설계 원본 (Notion에서 옮김) |
| [API 계약](../../contracts/api/auction.md) | 1차 API, 오류 코드, SSE 스트림 |
| [통합 ERD](../../architecture/erd.md) | 도메인 사이 연결 |

## 한 줄 요약

주최자가 경매를 등록하면, 회원은 크레딧을 확보한 채 더 높은 금액으로 입찰한다. 종료 직전 입찰은 종료 시각을 늘리고, 종료 시점의 최고 입찰자가 자기 금액으로 낙찰받아 크레딧이 차감된다.

```mermaid
flowchart LR
    A["등록 · SCHEDULED"] -->|starts_at| B["진행 · OPEN"]
    B -->|입찰 수락| C["크레딧 확보 · 이전 최고 해제 · 종료 시각 연장"]
    C --> B
    B -->|ends_at| D{"입찰 있음?"}
    D -->|예| E["낙찰 SOLD · 크레딧 차감 · 판매자 지급"]
    D -->|아니요| F["유찰 UNSOLD"]
```

## 1차 구현 현황

| 단계 | 내용 | 상태 |
|---|---|---|
| 0 | 문서 정리 (policy, invariants, state-machines, transactions, API 계약) | 완료 |
| 1 | 스키마 보강 마이그레이션 (`V20261112_1045`) | 완료 (#36) |
| 2 | 크레딧 지갑: 지급, 확보, 해제, 차감, 내역 | 완료 (#36) |
| 3 | 경매 등록·수정·삭제, 목록·상세 조회 | 완료 (#36) |
| 4 | 입찰: 검증, 크레딧 확보·해제, 연장, 중복 요청 | 완료 (#36) |
| 5 | 시작·종료 스케줄러, 낙찰 확정, 크레딧 차감 | 완료 (#36) |
| 6 | 실시간 전달 (SSE, 0.2초 모아 보내기) | 완료 (#129) |
| 7 | 결과 조회, 내 입찰 조회 | 완료 (#131) |
| 8 | 측정과 고도화 | 남음 |

## 2차 구현 현황 (결정 2026-11-30)

| 순서 | 내용 | 상태 |
|---|---|---|
| 1 | 정책·상태·불변식·계약 문서 | 완료 |
| 2 | 낙찰 대금 판매자 지급 (policy 7.3) | 구현 (#622) |
| 3 | 테스트 지급 제거, 충전 환불, 구매 내역 (7.2, 7.6) | 구현 (#623) |
| 4 | 모의 출금 (7.4) | 구현 (#624) |
| 5 | 탈퇴 제한과 소멸 (7.5) | 구현 (#625) |
| 6 | 알림 ([알림 정책](../notification/README.md)) | 구현 (#626) |
| 7 | 전체 테스트와 문서 정리 | 완료 (#627) |

### 2차 검증 (2026-12-01)

| 항목 | 결과 |
|---|---|
| 백엔드 `./gradlew build` (dev `fa4aabf`, #627 추가 테스트 전) | 1,818건 통과, 실패 0, 건너뜀 0, 교착 0 |
| 백엔드 `./gradlew build` (같은 커밋 + #627 추가 테스트) | 1,849건 중 1,848건 통과, 실패 1, 건너뜀 0, 교착 0. 실패는 `OrganizerConcertApiTest.deletionAndPerformanceCreationSerialize`이고 이번 변경과 무관하다. 공연 소프트 삭제(#648) 뒤 가능해진 "회차 생성 뒤 삭제 성공"(204/201)을 테스트가 허용하지 않아 실행 순서에 따라 실패한다 |
| 프론트 `npm run build` (같은 커밋) | 통과 |
| 환불 복구 테스트 (`CreditRefundRecoveryTest`, #627에서 추가) | 28건 통과 (거절 복구와 입찰 경합 20회 포함) |
| 버그 주입 | [mutants.md](mutants.md), [알림 정책](../notification/README.md) 9절 |

측정하지 않은 것: 낙찰 대금 지급, 환불, 알림을 넣은 뒤의 부하. 2026-11-27까지의 부하 결과는 이 기능들이 들어가기 전 값이다. 알림의 부하 값은 예측이다 ([알림 정책](../notification/README.md) 7절).

남은 한계:

- 탈퇴 확인과 커밋 사이에 시작된 경매 등록·충전·환불은 막지 못할 수 있다. 같은 회원의 모의 출금과 탈퇴가 동시에 오면 드물게 교착될 수 있다 ([transactions.md](transactions.md) TX-AU-9)
- 소멸 동의는 화면에서만 받는다
- 커밋 직후 서버가 종료되면 알림이 유실된다
- 이 검증은 Fake PG로 했다. 토스 테스트 결제로 환불까지 확인한 기록은 없다

아직 정하지 않은 것은 [policy.md](policy.md) 9절, 원본 대비 평가와 남은 일은 [phase1-review.md](phase1-review.md)에 있다.

## 테이블

| 테이블 | 역할 |
|---|---|
| `auctions` | 판매자, 물품, 가격 조건, 일정, 상태, `revision`. 입찰과 종료의 잠금 기준 행 |
| `auction_bids` | 수락된 입찰 전체. `bid_sequence`가 가장 큰 입찰이 현재 최고 입찰 |
| `auction_results` | 경매당 결과 하나 (`SOLD` 낙찰 / `UNSOLD` 유찰) |
| `credit_wallets` | 회원당 지갑 하나. 보유액, 묶인 금액 |
| `credit_holds` | 입찰 하나에 묶인 크레딧 (`HELD` / `RELEASED` / `CAPTURED`) |
| `credit_transactions` | 크레딧 변동 내역 |
| `credit_charges` | 충전 주문과 환불 상태 |
| `credit_withdrawals` | 모의 출금 |
| `auction_images` | 대표 이미지 URL. 지금은 경매당 `display_order = 0` 행 하나만 쓴다. 여러 장은 나중에 (#796) |

컬럼은 [통합 ERD](../../architecture/erd.md)와 `V20261111_1030`, `V20261111_1040` 마이그레이션에 있고, 제약·인덱스 보강은 `V20261112_1045`에 있다 ([invariants.md](invariants.md) 마지막 절).

design.md는 받은 그대로 두었다. policy, invariants, state-machines, transactions와 API 계약은 담당자(천종원)가 결정한 1차 구현 기준이다. 원본과 다르면 이 문서들을 따른다. 상태는 PROPOSED이며, 다른 도메인과 맞닿는 부분(권한 경로, 회원 닉네임 조회)은 해당 담당자 리뷰 후 확정한다.
