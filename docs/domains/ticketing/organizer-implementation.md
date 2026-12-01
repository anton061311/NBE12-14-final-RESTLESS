# 티켓팅 주최자 구현 계약

상태: 현재 구현 기록(dev, 2026-11-26)과 [주최자 정책](organizer-policy.md) 2026-11-26 개정에 따른 구현 예정 사항이다. 요청·응답은 [API 계약](../../contracts/api/ticketing.md)을 따른다.

## 1. 현재 구현

### 스키마

- `V20261124_1100`: `concerts`에 `description`, `period_start_date`, `period_end_date`, `duration_minutes`, `is_published`, `published_at`, `layout_id`(FK)를 추가했다. 기존 공연은 `is_published = TRUE`, `published_at = NULL`로 채웠다. 공통 가격 테이블 `concert_section_prices(concert_id, section_label, grade, price)`를 만들었다. PK는 `(concert_id, section_label)`이고 `price > 0` CHECK와 공연 FK가 있다.
- `V20261125_1000`: `is_published` DB 기본값을 TRUE로 바꿨다. 주최자 API는 엔티티가 FALSE를 명시해 초안을 만든다. 공개 여부를 지정하지 않은 직접 INSERT(다른 도메인 fixture 등)는 공개로 저장된다.

### 기능

| 기능 | 구현 |
|---|---|
| 공연 초안 생성·관리 조회 | ORGANIZER는 본인, ADMIN은 전체. 주최자 API로 만든 공연은 비공개 초안 |
| 공통 구역 가격 | 공개 전·회차 없음일 때 배치의 판매 가능 구역 전체를 교체. 삭제를 먼저 flush해 유일 제약 충돌을 피한다 |
| 공연장·배치 변경 | 공개 이력·회차 없음일 때. 실제로 바뀌면 공통 가격 삭제, 같은 값은 유지 |
| 회차 등록 | 단건·일괄(1~10개). 공통 배치·가격으로 판매 좌석을 같은 트랜잭션에서 생성. 일괄 검증 오류는 `details.performanceIndex`(0부터) |
| 회차 수정 | 공개 전, 선점·예약 이력이 없을 때 일정·구매 한도 수정 |
| 공개 | 공연과 모든 회차를 한 번에 공개. 모든 회차의 예매 시작이 DB 현재 시각보다 미래여야 한다. 재요청은 최초 공개 시각을 보존 |
| 고객 노출 | 고객 목록·상세·회차·좌석·예약 가능 수량·선점이 공개 여부를 확인. 결제 복구·티켓 조회는 공개 표식으로 막지 않는다 |
| 회차 삭제 | 선점·예약 이력이 없으면 판매 좌석을 지우고 회차를 soft delete. 이력 또는 좌석 상태 불일치는 409 |
| 공연 삭제 | 비공개 공연의 진행 중·환불 미완료 예약이 없으면 회차와 함께 soft delete. 이력 없는 판매 좌석 및 공통 가격 정리, 이력과 드롭·경매 참조 보존 |

### 잠금과 트랜잭션

- 공연 준비 변경(가격·배치·회차 생성·공개·삭제)은 공연 행 `PESSIMISTIC_WRITE`로 직렬화한다. 순서는 공연 행 → 회차 ID 오름차순 → 판매 좌석 ID 오름차순이다.
- 회차 등록은 READ_COMMITTED로 실행한다. 기본 REPEATABLE READ에서는 공연 행 잠금 전에 읽기 스냅샷이 고정돼, 동시에 커밋된 같은 시각 회차를 겹침 검사가 보지 못했다(`concurrentSingleCreationsCannotOverlap`).
- 선점은 회차 행에 `PESSIMISTIC_READ`(`PerformanceRepository.findSharedById`)를 건다. 공개된 공연의 회차 수정 요청은 회차 행을 잠그지 않고 400으로 거절해 진행 중인 선점을 기다리지 않는다(`publishedPerformanceUpdateDoesNotWaitForHolds`).
- 커밋 전 드롭 INSERT가 있으면 FK 공유 잠금 때문에 공연 삭제가 기다린 뒤 FK 위반으로 409가 된다(`concertDeletionWaitsForUncommittedDropReference`).
- 모듈 경계: concert의 application 인터페이스(`ReservationHistory`, `PerformanceSeatCreator`, `PerformanceSeatReadiness`)를 ticketing이 구현한다. ticketing은 공연 repository에 접근하지 않는다(`OwnedModuleBoundaryTest`).

### 테스트 위치

- `com.restless.concert.OrganizerConcertApiTest`: 주최자 API, 동시 회차 등록, 배치 변경, 삭제와 드롭·경매 참조
- `com.restless.concert.ConcertPublicationVisibilityTest`: 공개 기본값, 고객 노출·선점 차단, 드롭의 공개 공연 확인
- `com.restless.ticketing.application.TicketReservationHistoryTest`: 회차 삭제 시 판매 좌석 정리

## 2. 2026-11-26 정책 개정과의 차이

| 정책 | 현재 구현 | 해야 할 것 |
|---|---|---|
| 예매 오픈은 공연 단위 | 구현(#458): `concerts.booking_opens_at`, `PUT .../booking-opens-at`이 모든 회차에 반영 | - |
| 예매 마감 기본값 전날 오후 5시 | 구현(#458): 비우면 공연장 시간대 전날 17:00 | - |
| 첫 공개는 공연 예매 오픈이 미래 | 구현(#458): 공연 값이 미래이고 모든 회차가 같은 값 | - |
| 공개 뒤 회차 추가 | 시작·마감이 미래면 허용, 추가 회차는 수정 불가 | 공연 예매 오픈이 없는 기존 공연은 거절 |
| 비공개 전환·재공개 | 공개 여부 전환 및 최초 공개 시각 유지 | 좌석 캐시는 최대 0.5초 유지 |
| 공개 이력 | 구현(#458): `concerts.ever_published`, 삭제·배치 변경·가격·일정 제한이 이 값을 본다 | - |
| 주최 측 취소(100% 환불) | 공연·회차 취소와 예약 취소 표시, 티켓 취소, 매일 00:30 KST 전액 환불 배치 | 배치 결과 불명확은 공통 결제 재확인으로 해결 |
| soft delete | `deleted_at` 적용, 고객·주최자 조회와 겹침 검사에서 제외 | 티켓 이력 조회는 보존 |
| 회차 삭제와 선점 경합 | 회차 쓰기 잠금 아래 이력 확인, 선점은 공유 잠금 아래 삭제 여부 확인 | 주최 측 회차 취소 후 미완료 예약·환불이 없으면 이력을 보존하며 삭제 가능(환불 대상이 없던 선점 이력 포함) |
| 고객 환불 비율·취소 기한 | 구현(#462): 공연장 현지 날짜 기준 D-7 날짜까지의 100% 구간만 전액 환불(`TicketPaymentService.requestCustomerRefund`) | 공통 결제의 부분 환불 지원 전에는 80%·70% 구간을 거절. 정책상 고객 취소 기한(공연 전날 17:00) 이후도 거절하며, 현재 지원하는 D-7 전액 환불 구간은 이보다 먼저 끝난다 |

## 3. 예정 스키마 변경

모두 새 마이그레이션으로 추가한다. dev에 병합된 마이그레이션은 고치지 않는다. dev 병합은 자동 배포되므로, 마이그레이션이 있는 PR은 병합 전에 배포 영향을 확인한다.

| 대상 | 변경 | 기존 데이터 |
|---|---|---|
| `concerts.booking_opens_at` | 추가, NULL 가능 | 회차들의 예매 오픈이 모두 같으면 그 값, 다르면 NULL |
| `concerts` 공개 이력 (예: `first_published_at` 또는 `ever_published`) | 추가 | 기존 공개 공연은 이력 있음. 실제 공개 시각을 모르면 시각을 만들지 않는다 |
| `concerts.deleted_at`, `performances.deleted_at` | 추가, NULL 가능 | 모두 NULL |
| `concerts.status`, `performances.status` | CANCELLED 값 사용 | 변경 없음 |
| 예약·티켓 | 예약 `organizer_cancelled_at`과 기존 환불 상태로 처리 추적, 발급 티켓은 취소 상태 | 상태 CHECK 변경 없음 |
| `performances.booking_opens_at` | 유지. 회차 등록 때 공연 값을 복사해 선점 코드를 바꾸지 않는다 | 변경 없음 |

## 4. 운영 데이터 확인 (권한 있는 팀원, 선택)

병합 전 필수 확인이 아니다(2026-11-26 결정). 마이그레이션은 기존 데이터 상태와 관계없이 같은 규칙으로 동작하고, 운영 MySQL은 이미 배포된 마이그레이션(`V20261112_1045`, `V20261119_1802`, `V20261121_0900`)으로 `DROP CHECK`를 지원한다고 본다. DB 권한이 있는 팀원이 병합 뒤 health UP과 `flyway_schema_history`의 해당 버전 `success = 1`을 확인하고, 아래 SELECT로 별도 확인 대상을 점검한다. 결과에 따라 기존 데이터는 자동 보정하지 않고 정책 10절대로 다룬다.

```sql
-- 한 공연에서 회차 배치가 여러 개
SELECT concert_id, COUNT(DISTINCT layout_id) AS layouts
FROM performances GROUP BY concert_id HAVING COUNT(DISTINCT layout_id) > 1;

-- 한 공연에서 회차 예매 오픈이 여러 개
SELECT concert_id, COUNT(DISTINCT booking_opens_at) AS opens
FROM performances GROUP BY concert_id HAVING COUNT(DISTINCT booking_opens_at) > 1;

-- 같은 공연·등급인데 회차별 가격이 다름
SELECT p.concert_id, s.grade, COUNT(DISTINCT s.price) AS prices
FROM performance_seats s JOIN performances p ON p.id = s.performance_id
GROUP BY p.concert_id, s.grade HAVING COUNT(DISTINCT s.price) > 1;

-- 0원 판매 좌석
SELECT COUNT(*) FROM performance_seats WHERE price = 0;

-- 소요 시간이 없는데 회차가 있는 공연
SELECT c.id FROM concerts c
WHERE c.duration_minutes IS NULL AND EXISTS (SELECT 1 FROM performances p WHERE p.concert_id = c.id);

-- 비공개 공연 수 (주최자 API로 만든 초안)
SELECT COUNT(*) FROM concerts WHERE is_published = FALSE;
```

## 5. 향후 드롭·경매 연결 대비

정책 [8-1절](organizer-policy.md#8-1-티켓-보유자-전용-드롭경매-향후-연결)의 티켓 보유자 전용 드롭·경매 연결은 아직 드롭·경매 쪽에 없다. 쓰이지 않는 계약을 미리 만들지 않고, 티켓팅 구현이 아래를 깨지 않게 한다.

- 회차 ID를 안정적으로 유지한다. 티켓이 있는 회차는 물리 삭제하지 않는다(soft delete).
- 회차의 예매 마감·취소 기한·취소 여부를 concert application 조회로 얻을 수 있게 둔다. 드롭·경매가 시작 시점을 검사할 때 쓴다.
- 주최 측 취소는 발급 티켓을 취소 상태로 바꾼다. 그러면 보유 매수 조회가 자연히 0이 된다.
- 보유 매수 계약은 연결 작업 때 ticketing application에 추가한다. 기준은 (회원, 회차)별 발급 상태이며 취소되지 않은 티켓 수이고, 사용된 티켓도 센다.
- 회차 취소를 드롭·경매에 알리는 일은 후속 작업이므로 AFTER_COMMIT 이벤트 후보로 둔다. 핵심 상태(티켓·예약 취소)는 이벤트에 맡기지 않고 취소 트랜잭션에서 커밋한다.

## 6. 구현 단위 제안

1. **예매 시간 공연 단위화와 공개 이력:** `concerts.booking_opens_at`·공개 이력 마이그레이션, 회차 입력 변경, 예매 마감 기본값, 첫 공개 판정.
2. **공개 뒤 회차 추가와 비공개·재공개:** 추가 회차 검증·수정 차단, 비공개 전환·재공개 API, 비공개 커밋 뒤 선점 거절 동시성 테스트.
3. **soft delete:** `deleted_at` 마이그레이션, 조회·겹침·드롭 공개 확인에서 제외, 회차 삭제와 선점 경합 테스트.
4. **주최 측 취소와 전액 환불 배치:** 예약·티켓 상태, 배치, 불명확 결제 처리. 좌석 소유권·결제 불변식에 걸리므로 별도 PR로 한다.
5. **고객 환불 기한·비율:** 구현 완료(#462). 공연장 현지 날짜 기준 D-7 날짜까지 전액 환불하며, 공통 결제의 부분 환불 지원 전에는 80%·70% 구간을 거절한다.
