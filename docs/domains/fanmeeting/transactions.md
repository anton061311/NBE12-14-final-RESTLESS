# FanMeeting 트랜잭션

HTTP 응답·오류 코드는 [API 계약](../../contracts/api/fanmeeting.md)에 있다. 상태 전이 판정은 [state-machines.md](state-machines.md)를 따른다.

## 1. 잠금 규칙 (반드시 지킨다)

1. **격리 수준은 `REPEATABLE READ`**(MySQL 기본)다. 단, 결제 모듈이 부르는 Handler(6·7절)는 결제 모듈이 연 `READ_COMMITTED` 트랜잭션에서 실행된다. 그래서 Handler는 판정에 쓰는 행을 **먼저 잠근 뒤 읽는다**(잠그지 않은 조회는 바뀌지 않는 `event_id`만). 행사 생성·수정(12절)도 `READ_COMMITTED`다. 오픈 시각 잠금 행을 기다린 뒤 앞 트랜잭션이 커밋한 행사를 봐야 하기 때문이다.
2. **팬미팅 행 중에서는 항상 Event를 먼저 잠근다.** 그다음 Application → DrawRun → Order → Selection 순서. 오픈 시각 잠금 행(`fan_meeting_open_slot_lock`)은 행사 생성·수정만 잡고, 수정에서는 Event 다음에 잡는다(12절). 결제 모듈이 부르는 Handler(6·7절)는 결제 모듈이 결제 행을 먼저 잠근 상태라 `결제 행 → Event → Order → Selection`이 된다. **팬미팅 Worker와 API는 결제 행을 잠그지 않는다**(잠그면 Handler와 거꾸로 잠가 교착할 수 있다).
3. **Event를 읽고 붙잡기만 하면 `FOR SHARE`:** 응모, 응모 취소, 결제 준비·결과 반영(Handler), 만료, 결제 포기.
4. **Event를 고치거나 "세고 만드는" 일이면 `FOR UPDATE`:** 마감, 추첨 Claim·최종화, 승격(모집 완료 판정 포함).
5. **`FOR SHARE`로 잡은 트랜잭션은 Event 행을 고치지 않는다.** 공유 잠금에서 배타 잠금으로 올리면 서로 교착한다.
6. **Order로 시작하는 내부 처리**(결과 반영, 만료)는 잠그기 전에 `SELECT event_id FROM fan_meeting_orders WHERE order_id = ?`(일반 조회)로 행사를 얻고 2번 순서로 잠근다. `event_id`는 바뀌지 않는 값이다.
7. **잠금을 쥔 채 외부 호출(PG, Auth 조회)을 하지 않는다.** 외부 호출은 트랜잭션 전이나 커밋 후에 한다. Handler도 PG를 부르지 않는다(PG 호출은 결제 모듈이 트랜잭션 밖에서 한다).
8. **없는 행을 `FOR UPDATE`로 조회하지 않는다.** RR에서 빈 자리 잠금이 걸려 다른 행의 INSERT까지 막는다(3절).
9. **잠금 시간 초과(1205)·교착(1213)은 트랜잭션 전체를 롤백한다.** MySQL은 1205 때 문장만 롤백하므로 예외를 잡고 계속하지 않는다. 예외를 `@Transactional` 밖으로 던진다.
10. Spring: 같은 클래스 안에서 `@Transactional` 메서드를 호출하면 트랜잭션이 걸리지 않는다. 트랜잭션 경계와 재시도는 별도 빈으로 나눈다.
11. 현재 시각은 앱 `Clock` 빈에서만 얻는다. SQL `NOW()`, 코드의 `Instant.now()` 금지. 시각은 파라미터로 넘긴다.
12. 일반 트랜잭션 timeout 5초, 추첨 최종화 30초.

## 2. Open / Close Worker (1초)

- Open: `SCHEDULED` + `entry_opens_at <= now` → `Event FOR UPDATE` 후 상태 재확인 → `OPEN`.
  - 서버가 멈춰 있다가 돌아와 보니 `entry_closes_at`까지 이미 지났으면 **OPEN하지 않는다.** `SCHEDULED`로 두고 오류 로그 `FANMEETING_OPEN_MISSED`를 남긴다(운영자 처리. `MANUAL_REVIEW` 상태는 P0 범위 밖). 늦게라도 마감 전이면 OPEN한다.
  - 열 행사 조회는 `entry_opens_at <= now < entry_closes_at`만 찾고, 놓친 행사는 따로 찾는다. 놓친 행사가 한 번에 처리할 건수를 차지해 열어야 할 행사가 밀리지 않게 하기 위해서다.
  - `FANMEETING_OPEN_MISSED`는 서버마다 행사당 한 번만 남긴다(1초마다 같은 로그가 쌓이지 않게). 서버를 재시작하면 한 번 더 남는다.
- 행사마다 트랜잭션을 따로 쓴다. 하나가 실패해도 나머지는 계속하고, 실패는 오류 로그와 `fanmeeting.worker.failure` 메트릭으로 남긴다.
- **판정에 쓰는 시각은 `Event FOR UPDATE` 뒤에 읽는다**(1절 11번). 잠금을 기다리는 사이 오픈·마감 시각이 지났으면 지난 시각으로 판정한다.
- 설정 `restless.fanmeeting.worker.enabled`(기본 켜짐, 테스트에서는 끔), `fixed-delay-ms`(1000), `batch-size`(100).
- Close: `OPEN` + `entry_closes_at <= now` → 한 트랜잭션에서 `Event FOR UPDATE` → `CLOSED`, `closed_at`, DrawRun(`PENDING`, 새 `random_seed`(5절), `HMAC_SHA256_RANK_V1`) 생성.

## 3. 응모

**가입 시각 검사** (트랜잭션 전): 설정 `restless.fanmeeting.eligibility.joined-at-check.enabled`가 ON이면 `MemberPort.joinedAt(userId)`를 부른다.

- 조회 예외 → 503 `MEMBER_LOOKUP_FAILED` (저장하지 않음)
- 가입 시각 `>= first_notice_scheduled_at` → 403 `APPLICATION_NOT_ELIGIBLE`
- OFF면 검사하지 않는다.

**응모 1회 시도 = 트랜잭션 1개.** 첫 시도는 신규 응모 빠른 경로, 그 뒤는 기존 경로다.

```text
첫 시도 (신규 응모 빠른 경로, applyNew)
Event FOR SHARE
  status = OPEN, entry_opens_at <= now < entry_closes_at  (아니면 409 APPLICATION_WINDOW_CLOSED)
INSERT (APPLIED, applied_at = now, updated_at = now)       ← 내 응모 상태를 먼저 읽지 않는다
  성공 → COMMIT
  (event_id, user_id) 고유 키 위반(1062) → 이 트랜잭션 전체 롤백 → 기존 경로로 바꾼다(아래 실패 처리)

기존 경로 (apply: 고유 키 충돌 뒤, 또는 다른 이유로 재시도할 때)
Event FOR SHARE
  status = OPEN, entry_opens_at <= now < entry_closes_at  (아니면 409 APPLICATION_WINDOW_CLOSED)
SELECT application_id, status FROM fan_meeting_applications
 WHERE event_id = ? AND user_id = ?                     ← 잠금 없는 조회 (1절 8번)
  없음      → INSERT (APPLIED, applied_at = now, updated_at = now)
  APPLIED   → 409 ALREADY_APPLIED
  WITHDRAWN → SELECT ... FOR UPDATE (있는 행) → 상태 재확인
              → APPLIED, applied_at = now, updated_at = now
COMMIT
```

- 응모·취소의 현재 시각은 Event 잠금을 잡은 **뒤에** 읽는다. 잠금을 기다리는 사이 마감 시각이 지나면, 마감 Worker가 아직 돌지 않았어도 `APPLICATION_WINDOW_CLOSED`다. 기존 경로로 바꾼 뒤에도 행사를 다시 잠그고 시각을 **다시** 읽는다. 첫 시도는 마감 전이었어도 충돌 처리 중 마감 시각이 지나면 `APPLICATION_WINDOW_CLOSED`다.
- **빠른 경로를 두는 이유:** 신규 응모(가장 많은 경우)에서 DB 왕복 하나(내 응모 상태 조회)를 줄여, 커넥션을 잡고 있는 시간을 줄이려는 것이다. 이미 응모했거나 취소 뒤 재응모하는 경우는 실패한 INSERT와 롤백, 새 트랜잭션이 더해져 지금보다 비싸다.
- 빠른 경로는 없는 행을 잠가 조회하지 않는다(1절 8번 그대로). 중복은 `uk_fan_meeting_applications_event_user`(V20261111_1020)가 막는다.
- 이 키 이름은 `FanMeetingApplicationRetrier.EVENT_USER_UNIQUE_KEY` 상수로 코드에도 있다. 테이블의 고유 키가 둘이라 1062 번호만으로는 "이미 응모함"을 구분할 수 없어서, 오류 문구의 키 이름으로 구분한다. **마이그레이션에서 키 이름을 바꾸면 이 상수도 같이 바꾼다.** 안 바꾸면 응답(409)은 같지만 이미 응모한 사람의 요청이 재시도 1회(10~50ms 대기)로 처리되어 빠른 경로의 이득이 사라진다.
- 실패한 INSERT도 AUTO_INCREMENT 번호를 쓰므로 `application_id`에 빈 번호가 생길 수 있다. 추첨은 `application_id` 순서만 쓰고 연속을 가정하지 않는다(순위 키는 `application_id` 값의 HMAC이고, 후보는 `order by a.id`로만 읽는다). 응모 수 집계도 `COUNT`(status = APPLIED)라 번호와 무관하다.

**실패 처리** (트랜잭션 밖의 별도 빈 `FanMeetingApplicationRetrier`)

```text
빠른 경로의 (event_id, user_id) 고유 키 위반(1062)
  → 재시도가 아니라 경로 전환: 횟수에 넣지 않고, 쉬지 않고 기존 경로(새 트랜잭션)로 판정
그 밖의 1062 / 1213 교착 / 1205 잠금 시간 초과 / 쿼리 시간 초과 (빠른 경로·기존 경로 모두)
  → 그 트랜잭션은 전체 롤백된 상태 (1절 9번)
  → 10~50ms 무작위 대기 뒤 기존 경로로 응모 시도를 다시 한다 (Event 잠금·시각 확인·내 응모 재조회부터)
       APPLIED            → 409 ALREADY_APPLIED
       없음 또는 WITHDRAWN → 위 기존 경로 흐름
  → 최대 3회 (빠른 경로의 이 실패도 1회로 센다). 모두 실패하면 503 APPLICATION_BUSY
DB 전환 중 쓰기 불가: 1290 읽기 전용 / SQLState 08 연결 끊김·연결 실패 (#717)
  → 서버 안에서 다시 시도하지 않고 바로 503 APPLICATION_BUSY + Retry-After: 1
```

- **DB 전환 중 쓰기 불가는 서버가 기다리지 않는다 (#717).** 복제본 전환(ADR-0012) 동안 약 3초 쓰기가 막힌다. 서버가 기다리면 그동안 요청 스레드와 DB 연결을 잡으므로 바로 503을 주고 클라이언트가 다시 보낸다. 2026-12-01 전환 시험(앱 1대, 부하 0.2배)에서 응모 73건이 500으로 실패했고, 커밋된 데이터의 손실과 중복은 0건이었다.
- 다시 보내도 안전하다. `(event_id, user_id)` 고유 키가 중복을 막는다. 커밋은 됐는데 응답 전에 연결이 끊긴 경우도 다시 보내면 409 `ALREADY_APPLIED`다. 연결을 얻다가 실패한 경우(트랜잭션 시작 전)도 원인을 끝까지 따라가 같은 처리를 한다.
- 다른 탭에서 취소한 뒤 늦게 도착한 재시도는 다시 응모가 된다. 요청 키가 필요해 이번 범위에서 뺐다.

- 같은 회원의 첫 응모가 동시에 여러 건이면 하나만 INSERT에 성공하고 나머지는 고유 키 위반으로 기존 경로로 가서 409 `ALREADY_APPLIED`다. 같은 키 INSERT가 셋 이상 겹치고 먼저 들어간 트랜잭션이 롤백되면 InnoDB가 교착(1213)을 낼 수 있는데, 위 재시도로 처리한다.

- **쿼리 시간 초과도 재시도한다.** 트랜잭션 timeout(5초, 1절 12번)이 MySQL `innodb_lock_wait_timeout`(기본 50초)보다 짧아서, 잠금을 오래 기다리면 1205보다 쿼리 시간 초과(`MySQLTimeoutException`)가 먼저 난다. DB 설정은 팀 공용이라 바꾸지 않는다. 최악이면 5초씩 3회, 약 15초 뒤 503이다. 잠금을 받은 직후 다음 쿼리 전에 5초가 이미 지난 경우(Spring `TransactionTimedOutException`)도 같은 이유로 재시도한다.
- 재시도는 이전 시도의 결과를 따로 재조회하지 않고 기존 경로로 응모 시도를 처음부터 다시 한다. 기존 경로가 Event 잠금·시각 확인 뒤 내 응모를 다시 읽으므로 위 흐름(APPLIED면 409)과 같다.
- 재시도와 최종 실패는 로그 `FANMEETING_APPLY_RETRY`, `FANMEETING_APPLY_BUSY`에 이유(오류 번호, `QUERY_TIMEOUT`, DB 전환 중이면 `DB_READ_ONLY`·`DB_CONNECTION`)를 남긴다. 메트릭 `fanmeeting.apply.busy{reason}`도 올린다 (#717). 측정(C46)에서 건수를 센다.

- **마감 판정은 커밋 기준.** 커밋돼야 성공 응답. 서버 도착 시각으로 소급하지 않는다. 정확히는 "공유 잠금 안에서 확인한 `now < entry_closes_at`이고, 마감 Worker의 CLOSED 전환보다 먼저 커밋된 응모"다. 시각 확인 뒤 잠금 대기로 커밋이 마감 시각을 조금 넘겨도, 공유 잠금 때문에 마감 Worker가 그 커밋을 기다리므로 성공이고 추첨 후보다.
- 재시도 사이에 마감 시각이 지나면 재시도는 `APPLICATION_WINDOW_CLOSED`다(커밋 기준 마감과 같다).

## 4. 응모 취소

`Event FOR SHARE`(OPEN·시각 확인) → Application 일반 조회 → 있으면 `FOR UPDATE` → `APPLIED`면 `WITHDRAWN`(`applied_at` 유지, `updated_at = now`). 없거나 이미 `WITHDRAWN`이면 409 `APPLICATION_NOT_ACTIVE`.

## 5. 추첨 (Draw Worker, 5초)

**seed와 순위 키 (바이트 규칙)**

- seed: 마감 트랜잭션에서 `SecureRandom`으로 32바이트, `random_seed BINARY(32)`.
- 순위 키: `HmacSHA256(key = seed 32바이트, message = ByteBuffer.allocate(8).putLong(application_id).array())` (8바이트 big-endian).
- 정렬: 순위 키를 `Arrays.compareUnsigned`로 오름차순, 같으면 `application_id` 오름차순.

**① Claim (트랜잭션)**

```text
Event FOR UPDATE → DrawRun FOR UPDATE
DrawRun COMPLETED면 종료
잠금 뒤 Clock으로 now를 읽음
claim 가능한 상태(PENDING 또는 lease 만료 RUNNING)에서
  now + 60분 > promotion_closes_at이면 lease를 가져가지 않고 빈 결과
  Event·DrawRun·attempt_count 변경 없음, compute 호출 없음
  FANMEETING_DRAW_TOO_LATE 및 fanmeeting.worker.failure{action=draw-too-late}
  최종화와 같은 행사별 집합으로 서버마다 한 번만 로그·지표 기록
now + 60분 == promotion_closes_at이면 허용
PENDING 이거나 (RUNNING + lease_until < now) 이면
  lease_token = 새 UUID, lease_until = now + 2분, attempt_count += 1, status = RUNNING, started_at(처음이면)
  Event CLOSED면 DRAWING
COMMIT
```

**② 계산 (트랜잭션 밖)**

1. `APPLIED` Application을 `application_id ASC`로 읽는다.
2. `MemberPort.activeMemberIds`로 탈퇴 회원을 뺀다(1,000개씩). 응모 행은 건드리지 않는다.
3. 순위 키로 정렬한다.
4. 앞에서 `winner_limit`명 WINNER, 다음 `reserve_limit`명 RESERVE. 순번은 1부터.

**③ 최종화 (트랜잭션)**

```text
Event FOR UPDATE → DrawRun FOR UPDATE
DrawRun COMPLETED면 아무것도 하지 않고 종료 (이미 최종화됨, 멱등. 정상 종료로 로그만)
lease_token 일치 확인 (다르면 아무것도 저장하지 않고 종료)
잠금 뒤 Clock으로 now를 읽음
now + 60분 > promotion_closes_at이면 저장 없이 종료
  Event DRAWING과 DrawRun RUNNING 그대로, Selection·Order·알림 없음
  FANMEETING_DRAW_TOO_LATE eventId=... 및 fanmeeting.worker.failure{action=draw-too-late}
  서버마다 행사당 한 번만 로그·지표 기록. 재시작하면 다시 한 번 기록. 운영자 처리
같은 시각(now + 60분 == promotion_closes_at)은 최종화 허용
Selection 저장 (WINNER = PAYMENT_PENDING, RESERVE = WAITING, user_id = 응모의 user_id)
WINNER마다 Order 저장 (amount = fee_amount, issued_at = now, user_id = Selection의 user_id)
DrawRun COMPLETED, candidate_count(탈퇴 제외 후), completed_at
Event PAYMENT_IN_PROGRESS (후보 0명이면 RECRUITMENT_COMPLETED)
COMMIT
→ 커밋 뒤 WINNER Order 목록을 알림 요청 (11절)
```

- **최종화는 멱등이다.** 같은 DrawRun에 최종화가 두 번 와도(재시도, 늦게 살아난 Worker) 먼저 `COMPLETED`를 확인하고 아무것도 저장하지 않는다. 그다음 `lease_token`을 확인한다. 순서가 바뀌면 이미 완료된 추첨에 같은 token을 가진 재시도가 Selection을 또 넣으려다 UNIQUE 위반으로 실패한다.
- 저장 중 오류가 나면 전체 롤백(일부만 남지 않음).
- seed와 `lease_token`은 응답·로그에 내보내지 않는다.
- 최종화의 token 확인은 "DrawRun이 RUNNING이고 token이 같은가"로 한다. 그래서 완료된 추첨은 token 확인에서도 막히지만, 완료 확인을 먼저 두어 로그를 나눈다(`FANMEETING_DRAW_ALREADY_FINALIZED`, `FANMEETING_DRAW_LEASE_LOST`).
- Draw Worker는 추첨마다 따로 처리하고, 실패는 `FANMEETING_DRAW_FAILED` 로그와 `fanmeeting.worker.failure{action=draw}`로 남긴다. 실패한 추첨은 lease(2분)가 끝난 뒤 다시 가져간다. 설정 `restless.fanmeeting.worker.draw-fixed-delay-ms`(5000).
- **재현성:** 탈퇴 여부는 계산 시점에 조회한다. lease 만료 뒤 재계산은 다른 후보 집합이 될 수 있지만, 최종화는 한 번만 커밋되므로 결과는 하나다. INV-FM-05는 "같은 후보 집합이면 같은 결과"다.

## 6. 결제 시작 (공통 결제 API)

팬미팅은 결제 시작 API를 따로 두지 않는다. 손님은 **공통 결제 API**를 부르고([주문·결제 API](../../contracts/api/payment.md)), 결제 모듈이 팬미팅 Handler(`FanMeetingPaymentResultHandler`, `PayableType.FAN_MEETING`)를 부른다.

```text
POST /api/payments {payableType: FAN_MEETING, payableId: orderId}, 헤더 Idempotency-Key
[결제 모듈 트랜잭션] 결제 행 잠금 → Handler.load(orderId)
  SELECT event_id (일반 조회) → Event FOR SHARE → Order FOR UPDATE → Selection FOR UPDATE
  Event PAYMENT_IN_PROGRESS 아님, 또는 Order PENDING_PAYMENT 아님 → empty (결제 모듈이 409 PAYMENT_NOT_PAYABLE)
  attempt_requested_at이 NULL이면 now로 기록        ← 한 번 기록하면 지우지 않는다
  반환: 주문 회원, Order.amount, 행사 제목, paymentDeadline()
  → 결제 모듈이 회원(다르면 404 PAYMENT_TARGET_NOT_FOUND)·기한(지났으면 409 PAYMENT_WINDOW_EXPIRED)을 확인하고 시도(READY)를 만든다
COMMIT (결제 행과 주문이 함께 커밋되거나 함께 롤백)

POST /api/payments/confirm
[결제 모듈 트랜잭션] 결제 행 잠금 → Handler.onApprovalStarting(orderId, 시도)
  같은 순서로 잠금. 잠근 뒤 읽은 now < paymentDeadline() 이고 Order PENDING_PAYMENT면
  payment_id = 이 시도, 받아들임. 아니면 거절 → 결제 모듈이 PG를 부르지 않는다
COMMIT
[트랜잭션 밖] 결제 모듈이 PG 승인 호출 → 결과를 7절 Handler로 알려 준다
```

- 금액·기한은 요청 값이 아니라 `load()`가 돌려준 서버 값이다(INV-08).
- 같은 대상에 READY 시도가 있는데 다른 키로 오면 결제 모듈이 이전 READY를 닫고(`SUPERSEDED`) 새 시도를 만든다. 승인 중(PROCESSING)이면 409 `PAYMENT_ATTEMPT_IN_PROGRESS`, 결과 모름(UNKNOWN)이면 409 `PAYMENT_UNDER_REVIEW`다. 공통 규칙을 그대로 따른다.
- 시도가 실패하면 클라이언트는 **새 키**로 다시 결제를 준비한다.
- `attempt_requested_at`은 결제 결과와 관계없이 지우지 않는다. 그래서 결제 준비를 한 번이라도 요청한 주문은 포기할 수 없다(9절).
- 참가비 0원 주문은 결제 모듈이 `FREE_ORDER`로 거절한다(결제 준비 기록도 남지 않는다). 손님이 확정 API를 불러 결제 없이 확정한다(9.1절).

## 7. 결제 결과 반영 (`FanMeetingPaymentResultHandler`)

결제 모듈이 결제 상태를 바꾸는 **같은 트랜잭션 안에서** 부른다. Handler는 `@Transactional(propagation = MANDATORY)`다. 새 트랜잭션을 열면 결제와 주문이 따로 커밋돼 원자성이 깨진다.

```text
[결제 모듈] 결제 행 잠금
[잠그기 전] SELECT event_id FROM fan_meeting_orders WHERE order_id = ?
Event FOR SHARE → Order FOR UPDATE → Selection FOR UPDATE
판정(현재 시각은 잠근 뒤에 읽는다)
COMMIT (결제 모듈)
```

| 호출 | 판정 | 결과 |
|---|---|---|
| `onApproved` | `PAID`이고 같은 시도 | 받아들임(중복, 변화 없음) |
| | Order가 `PENDING_PAYMENT`·`PAYMENT_REVIEW` 아님, 또는 현재 시도(`payment_id`) 아님 | 거절, 상태 변화 없음. 결제 모듈이 보상 취소 |
| | 승인 금액 ≠ 주문 금액 | `REFUND_PENDING`, Selection `EXPIRED`, 거절 → 보상 취소 |
| | `approvedAt > 기한` | `REFUND_PENDING`, Selection `EXPIRED`, 거절 → 보상 취소 |
| | 그 외 (`approvedAt <= 기한`, 같으면 기한 안) | `PAID`(`paid_at = approvedAt`), Selection `CONFIRMED` |
| `onFailed` (승인 시작한 시도) | 현재 시도이고 `PENDING_PAYMENT`·`PAYMENT_REVIEW` | `payment_id` 비움, 보류 시각 비움. 기한 남음 → `PENDING_PAYMENT`(다시 결제 가능), 지남 → Order·Selection `EXPIRED` |
| `onFailed` (승인 시작 전에 닫힌 시도) | `PENDING_PAYMENT`이고 진행 중인 시도 없음 | 위와 같은 기한 판정 |
| `onUnknown` | 현재 시도이고 `PENDING_PAYMENT` | `PAYMENT_REVIEW`, `review_started_at = now`. 이미 보류면 변화 없음 |
| `onRefunded` (보상 취소) | `REFUND_PENDING`이고 그 시도 | `REFUNDED` |
| | 그 외(현재 시도가 아니어서 거절한 승인의 환불) | 변화 없음, 로그 |

- 처음 반영하는 승인은 결과(`PAID` 또는 `REFUND_PENDING`)와 함께 `approved_attempt_id`에 그 시도를 기록한다.
- 결과 모름은 실패로 처리하지 않는다. 최종 결과는 결제 모듈의 미완료 결제 재확인 작업이 **같은 시도로** `onApproved` 또는 `onFailed`로 다시 알려 준다.
- **만료(`EXPIRED`) 뒤 승인:** 결제 모듈은 실패로 닫힌 시도를 승인하지 않으므로 계약 위반이다. 거절해 보상 취소하고 주문·선발은 `EXPIRED`로 둔다(정원 초과 방지, 자리를 되돌리지 않는다). 로그 `FANMEETING_APPROVAL_NOT_CURRENT`.
- 손님 환불(`onRefundRequesting`)은 P0 범위 밖이라 기본 구현(거절)을 쓴다.
- 거절 사유: `FANMEETING_NOT_PAYABLE`, `FANMEETING_ORDER_NOT_FOUND`, `FANMEETING_STALE_ATTEMPT`, `FANMEETING_AMOUNT_MISMATCH`, `FANMEETING_LATE_APPROVAL`.

## 8. 만료 Worker (1분)

결제를 준비한 시도의 결과(승인·실패·결제창만 열고 기한 지남)는 결제 모듈이 Handler로 알려 준다(7절). 만료 Worker는 **결제 모듈이 알려 줄 수 없는 주문**만 맡는다.

대상: ① `PENDING_PAYMENT` + 기한 경과 + 진행 중인 시도 없음(`payment_id IS NULL`: 결제를 준비하지 않았거나, 실패 뒤 다시 결제하지 않음), ② `PAYMENT_REVIEW` 30분 경고.

```text
① 만료 — 주문마다:
  [트랜잭션]
    SELECT event_id (일반 조회) → Event FOR SHARE → Order FOR UPDATE → Selection FOR UPDATE
    now = Clock (잠근 뒤)
    다시 확인(PENDING_PAYMENT, 기한 경과, payment_id NULL) → Order EXPIRED, Selection EXPIRED
  COMMIT

② 보류 경고 — 주문마다:
  [트랜잭션]
    SELECT event_id (일반 조회) → Event FOR SHARE → Order FOR UPDATE
    now = Clock (잠근 뒤)
    다시 확인(PAYMENT_REVIEW, review_started_at + 30분 <= now, review_warned_at NULL)
       → 경고 로그 FANMEETING_PAYMENT_REVIEW_STALE(orderId, 경과), review_warned_at = now
  COMMIT
```

- 결제 행은 잠그지 않는다(1절 2번). 남은 READY 시도는 승인 시작 때 Handler가 Order를 잠그고 기한을 다시 보므로, 만료된 주문은 승인되지 않는다.
- 후보는 잠금 없이 찾고(①은 `status`·`issued_at`, ②는 `status`·`review_started_at`), 주문마다 잠근 뒤 다시 확인한다. 승인 시작이 먼저 주문을 잠갔으면 기다리던 만료는 `payment_id`가 채워진 것을 보고 만료하지 않는다.
- ②는 Order의 `review_warned_at`만 바꾸고 Selection은 바꾸지 않으므로 Selection을 잠그지 않는다. 잠금 순서(Event → Order)는 ①과 같다.
- ①과 ②는 주문마다 따로 트랜잭션을 쓴다. 하나가 실패해도 나머지는 계속하고, 실패는 오류 로그와 `fanmeeting.worker.failure` 메트릭으로 남긴다. 한 번에 `batch-size`건씩 조회한다.
- **한 회차에서 대상이 없어질 때까지 묶음을 반복한다.** 당첨자의 주문은 추첨 최종화 때 한꺼번에 발급돼 기한도 같이 끝난다. 한 회차에 한 묶음만 처리하면 만료가 밀리고 승격도 그만큼 늦어진다. 만료는 `(issued_at, order_id)`, 보류 경고는 `(review_started_at, order_id)` 순서로 마지막 조회 위치 뒤부터 이어 읽는다. 성공 여부와 무관하게 커서를 전진하므로 실패한 앞 묶음이 뒤 주문을 막지 않는다. 멈추는 때는 묶음이 `batch-size`보다 적거나 100묶음을 채웠을 때다. 처리 0건 종료 조건은 쓰지 않는다. 다음 회차는 커서 없이 처음부터 시작해 실패 건도 다시 시도한다.
- 확정하지 않은 0원 주문도 ①로 만료한다.
- 보류는 시간이 지나도 자동으로 확정·탈락시키지 않는다. P0에서는 30분 경고까지만 하고, 운영자 수동 처리는 P1이다.

## 9. 결제 포기

`POST /api/fan-meetings/{eventId}/orders/{orderId}/decline`

```text
Event FOR SHARE                                      (없으면 404 FAN_MEETING_NOT_FOUND)
SELECT event_id FROM fan_meeting_orders WHERE order_id = ?   ← 잠금 없는 조회 (1절 8번)
  없거나 다른 행사 → 404 ORDER_NOT_FOUND
Order FOR UPDATE (있는 행)
다른 회원 주문 → 404 ORDER_NOT_FOUND
Selection FOR UPDATE
Order PENDING_PAYMENT 아님 → 409 ORDER_NOT_PAYABLE
attempt_requested_at NOT NULL → 409 DECLINE_NOT_ALLOWED ("결제를 시작한 주문은 포기할 수 없어요")
now >= paymentDeadline() → 409 PAYMENT_WINDOW_EXPIRED
Order CANCELLED, Selection DECLINED
COMMIT
```

- 되돌리기 없음. 빈자리는 다음 승격 회차가 채운다.
- 결제 준비(6절 `load`)와 같은 Order 잠금으로 직렬화되므로 동시에 와도 하나만 성공한다.
- 주문이 이 행사 것인지는 잠그기 전에 일반 조회로 확인한다. 없는 주문 번호를 `FOR UPDATE`로 찾으면 빈 자리 잠금이 걸려 추첨·승격의 주문 INSERT를 막기 때문이다(1절 8번). `event_id`는 바뀌지 않는 값이다.
- 성공하면 200과 주문([API 계약](../../contracts/api/fanmeeting.md))을 돌려준다.

### 9.1 0원 주문 확정

`POST /api/fan-meetings/{eventId}/orders/{orderId}/confirm`

참가비가 0원인 주문은 공통 결제를 거치지 않는다(6절). 손님이 기한 안에 확정을 누르면 결제 없이 확정한다. 누르지 않으면 유료 주문과 똑같이 8절 만료 Worker가 만료하고 빈자리는 승격으로 채운다.

```text
9절과 같은 순서로 잠근다 (Event FOR SHARE → Order FOR UPDATE → Selection FOR UPDATE, 404 규칙도 같다)
0원 주문이고 이미 PAID → 200, 아무것도 바꾸지 않는다 (중복 요청)
0원 주문이 아님, 또는 Order PENDING_PAYMENT 아님, 또는 Event PAYMENT_IN_PROGRESS 아님 → 409 ORDER_NOT_PAYABLE
now >= paymentDeadline() → 409 PAYMENT_WINDOW_EXPIRED
Order PAID (paid_at = now), Selection CONFIRMED
COMMIT
```

- 결제 시도가 없으므로 `payment_id`, `approved_attempt_id`, `attempt_requested_at`은 NULL로 남는다. 그래서 확정 전에는 포기(9절)도 할 수 있다.
- 포기·만료와 같은 Order 잠금으로 직렬화된다.

보류 수동 처리는 P1이다. P0에서는 만들지 않고, 보류가 30분을 넘으면 8절의 경고 로그만 남긴다. 운영자 수동 처리(결제 모듈과 함께 확정하는 방식)는 실제 결제 연동과 같이 P1에서 만든다.

## 10. 승격 Worker (30초) + 모집 완료

대상: `PAYMENT_IN_PROGRESS`인 Event.

```text
[트랜잭션 밖] 승격 후보 미리 조회: WAITING을 rank ASC로 (빈자리 × 2)명, MemberPort.activeMemberIds로 탈퇴 여부 확인

[트랜잭션]
Event FOR UPDATE, status = PAYMENT_IN_PROGRESS 확인
occupied = Selection(CONFIRMED, PAYMENT_PENDING) 수
vacancy = winner_limit - occupied

승격 (아래 둘 다 만족할 때만):
  야간 아님 (Asia/Seoul 23:00부터 09:00 전까지가 야간. 23:00:00은 금지, 09:00:00은 허용)
  now + 60분 <= promotion_closes_at
  → WAITING을 rank ASC로 FOR UPDATE 하며 하나씩:
       탈퇴자면 NOT_NEEDED로 바꾸고 다음 순번
       아니면 PAYMENT_PENDING + Order(amount = fee_amount, issued_at = now, user_id = Selection의 user_id)
     vacancy명을 채우거나 WAITING이 바닥날 때까지
     미리 조회한 범위를 넘으면 이번 회차는 거기서 멈추고 다음 회차에 이어 감

모집 완료 판정 (PAYMENT_REVIEW 0건일 때만):
  1. CONFIRMED >= winner_limit
  2. WAITING 0명이고 PAYMENT_PENDING 0명
  3. now >= promotion_closes_at 이고 PAYMENT_PENDING 0명
  → 남은 WAITING은 NOT_NEEDED, Event RECRUITMENT_COMPLETED
COMMIT
→ 커밋 뒤 승격 Order 목록을 알림 요청 (11절)
```

- 승격은 매번 다시 세서 빈자리만큼만 하므로 여러 번·동시에 돌아도 안전하다.
- **빈자리와 모집 완료 판정에 쓰는 인원은 `Event FOR UPDATE` 뒤에 센다.** 트랜잭션의 첫 문장이 행사 잠금이어야 한다. 자리를 바꾸는 다른 처리(결제 결과, 만료, 포기, 0원 확정)는 모두 Event를 `FOR SHARE`로 쥐므로, 배타 잠금을 얻은 뒤에는 진행 중인 변경이 없다. `REPEATABLE READ`에서는 트랜잭션의 첫 일반 조회 때 스냅샷이 정해지므로, 잠그기 전에 일반 조회가 하나라도 끼면 낡은 인원으로 세게 된다. 현재 시각도 잠근 뒤에 읽는다.
- 트랜잭션 밖에서 미리 센 빈자리는 "탈퇴 여부를 몇 명까지 확인할지"에만 쓴다. 승격이 잠금을 기다리는 사이 자리가 더 비면 같은 회차에 채우되, 미리 확인한 범위(빈자리 × 2명)까지만 채운다.
- Worker는 결제 진행 중인 행사를 `event_id` 순서로 `batch-size`개씩 끝까지 훑는다. 행사마다 트랜잭션을 따로 쓰고, 실패는 `FANMEETING_PROMOTION_FAILED` 로그와 `fanmeeting.worker.failure{action=promotion}`으로 남긴 뒤 다음 행사로 넘어간다. 설정 `restless.fanmeeting.worker.promotion-fixed-delay-ms`(30000).
- `REFUND_PENDING`은 모집 완료를 막지 않는다.
- 야간에도 모집 완료 판정은 한다.

- 승격 preview의 시각은 잠금 전 최적화용이다. `isPromotionAllowed`가 거짓이면 회원 조회 없이 빈 Preview를 반환한다. 실제 승격·완료 판정은 항상 Event 잠금 뒤 새 Clock 시각으로 다시 한다.
- 잠금 뒤 집계한 WAITING이 0명이면 빈 예비 범위의 FOR UPDATE 조회를 생략하고 모집 완료만 처리한다.

## 11. 알림 요청

알림함에 저장한다 (#683). 종류와 문구는 [알림 정책](../notification/README.md) 2절.

| 언제 | 방법 |
|---|---|
| 추첨 최종화 커밋 뒤 | Worker가 당첨 목록 전체를 `NotificationRequestPort`에 한 번에 넘긴다 |
| 승격 커밋 뒤 | Worker가 승격 목록 전체를 한 번에 넘긴다 |
| 기한 만료, 확인 중이던 결제의 확정·실패, 자동 환불 완료 | 상태를 바꾼 트랜잭션에서 `FanMeetingOrderResultEvent`를 발행하고 커밋 뒤 리스너가 받는다 |

- 상태가 실제로 바뀔 때만 발행한다. 결제 결과를 두 번 받아도 알림은 한 번이다.
- 트랜잭션이 롤백되면 알림이 없다. [ADR-0001](../../decisions/0001-event-handling.md)의 "후속 작업은 커밋 뒤에만" 원칙과 같다.
- 저장은 알림 전용 스레드가 한다. 요청·Worker 스레드는 알림 때문에 DB를 쓰지 않는다. 잠금 순서와 트랜잭션은 바뀌지 않는다.
- 당첨·승격은 목록 하나를 작업 하나로 저장하므로 당첨자가 많아도 대기열(1,000)을 채우지 않는다.

## 12. 행사 생성과 오픈 전 수정·취소

생성(`READ_COMMITTED`): 도메인 검증 → 30분 단위 확인 → 오픈 시각 잠금 행 FOR UPDATE → 같은 시각의 SCHEDULED·OPEN 행사가 있으면 409 `FAN_MEETING_OPEN_TIME_TAKEN` → INSERT → COMMIT. 잠금 행이 생성끼리, 생성과 수정을 한 줄로 세워 같은 시각 행사가 둘 생기지 않는다.

회원 application 서비스로 ADMIN 여부를 잠금 전에 확인한다. 행사 존재는 일반 조회로 먼저 확인해 없는 행을 FOR UPDATE로 찾지 않는다.
Event FOR UPDATE → 잠금 뒤 Clock → 주최자 또는 ADMIN 권한과 상태·기존 오픈 시각 재확인 → 수정 또는 취소 → COMMIT.
수정(`READ_COMMITTED`)은 생성과 같은 검증 메서드로 계산한 새 시각·조건을 저장한다. 오픈 시각이 바뀌면 Event 다음에 오픈 시각 잠금 행을 잡고 생성과 같이 확인한다. Worker와 응모는 잠금 행을 잡지 않아 이 순서와 교착하지 않는다. 취소는 CANCELLED이면 멱등 종료하며 그 외에는 SCHEDULED이고 now < entry_opens_at이어야 한다.
Open Worker도 같은 Event 배타 잠금을 사용한다. 변경이 먼저 커밋하면 Worker는 새 시각·취소 상태를 보고 열지 않는다. 오픈이 먼저 커밋하면 수정·취소는 잠금 뒤 OPEN을 보고 거절한다.
수정과 취소도 직렬화된다. 취소가 먼저면 수정은 409다. 수정이 먼저이고 새 오픈 전이면 후속 취소도 가능하므로 두 응답이 200이고 최종 상태 CANCELLED일 수 있다.
목록은 읽기 전용 트랜잭션이며 잠금을 잡지 않는다.
