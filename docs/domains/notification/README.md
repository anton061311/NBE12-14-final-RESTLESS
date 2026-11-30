# 알림

> 관련 코드: 없음 (`com.restless.notification`에 둘 예정)
>
> 상태: DECIDED (2026-11-30), 미구현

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
| 추월 묶기 | 같은 경매의 안 읽은 추월 알림이 있으면 새로 만들지 않고 최신 내용으로 바꾼다. 읽은 뒤의 추월은 새 알림이다. 더 오래된 사건으로 덮어쓰지 않는다 |
| 읽음 | 알림함에서 항목을 누르거나 "모두 읽음"을 누를 때. 되돌리지 않는다 |
| 보관 | 생긴 지 90일이 지나면 읽음과 상관없이 지운다 |
| 유실 | 허용한다. 알림 실패가 입찰, 낙찰, 환불을 되돌리지 않는다 |

## 4. 화면

```text
오른쪽 위 알림 버튼 (안 읽은 개수)
  → 작은 목록 (최근 5개)
      → 항목을 누르면 알림함 페이지
          → 항목을 누르면 읽음 처리하고 경매 상세 또는 구매 내역으로 이동
```

안 읽은 개수는 **60초마다** 조회한다. 탭이 보일 때만 조회하고, 경매 상세 화면에서는 멈춘다. 처음 조회 시각을 0~60초로 흩어 동시에 몰리지 않게 한다. 로그인하지 않았으면 조회하지 않는다.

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

## 6. 관측

- `notification.saved{type}`, `notification.failure{stage}` (`stage` = `rejected` 대기열 초과, `save` 저장 실패, `cleanup` 삭제 실패), 저장 대기열 길이
- 낙찰·유찰 결과 수와 알림 수를 비교하는 누락 확인 쿼리를 둔다. 추월은 묶여서 수를 비교할 수 없으므로 실패 메트릭으로 본다. 쿼리가 세지 못하는 유실도 있다 (서버가 커밋 직후 종료된 추월 알림)

## 7. 부하 (예측, 측정 전)

- 알림 저장: 수락된 입찰에만 생긴다. 2026-11-27 몰림(8,000~10,000건)에서 수락은 3~8건이었다. 입찰이 계속 수락되는 조건에서는 늘어나므로 도입 뒤 측정한다
- 안 읽은 개수 조회: 8,000명이 모두 일반 화면에 있으면 초당 약 133건이다. 1건에 CPU 1~2ms라고 가정하면 서버 1대(2 vCPU)의 약 7~13%다
