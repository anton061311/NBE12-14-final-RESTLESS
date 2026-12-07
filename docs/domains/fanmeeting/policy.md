# FanMeeting 정책

## 1. 범위

### P0 포함

공개 목록, 오픈 전 수정·취소, 행사 생성(주최자·관리자), 응모·취소·재응모, 응모 기간 자동 열기·마감, 결정적 추첨(당첨·예비), 당첨자 결제 기한(60분) 안 결제, 결제 포기, 결제 결과 보류, 기한 만료, 빈자리 예비 승격, 모집 완료, 관리자 summary.

### 만들지 말 것 (P0 범위 밖)

아래는 구현하지 않는다. 필요해 보여도 만들지 않고 TODO 주석도 남기지 않는다.

- Outbox/Inbox 테이블, Kafka, Redis, 캐시
- 실제 Common Payment·PG 연동, 환불 명령, `payment_version`
- Push·이메일 발송, 혜택 알림 구독, 기한 임박 알림, 탈락 알림 (알림함 저장은 #683에서 추가)
- 잔여석 판매(`LEFTOVER`), `leftover_*` 컬럼, `payment_deadline_at` 컬럼
- 랜덤 오픈 시각, 1차 알림, Schedule API, 설정 잠금
- 오픈 후 이벤트 취소·환불 정산 (P1, 결제 모듈 일괄 환불 합의 뒤), `EVENT_COMPLETED`, `MANUAL_REVIEW` 자동 전환
- 응모 B안(시각 판정), Lease 갱신, 추첨 지수 backoff
- 보류 수동 처리 기록 테이블(로그로 대신), 관리자 화면
- 회원 정지, 본인인증, 티켓 보유자 한정
- 결제 후 참가 취소·환불
- 보류 수동 처리 API(`review-resolution`) — P1. P0는 30분 경고 로그까지만
- 실제 결제 모듈 수준의 결제 경합·복구: 승인 전 PROCESSING 전환, 결제창 재진입, 시계 차이, 결제 모듈 버전 대조 — P1에서 결제 담당과 정한다

enum에는 v0.8의 전체 값을 선언해도 된다. 전이는 이 폴더에 적힌 것만 구현한다.

## 2. 용어

| 용어 | 뜻 |
|---|---|
| Event | 팬미팅 행사 1개 (`fan_meeting_events`) |
| Application | 회원의 응모 1건 (`fan_meeting_applications`) |
| DrawRun | 행사의 추첨 실행 1건 (`fan_meeting_draw_runs`) |
| Selection | 추첨으로 뽑힌 당첨(WINNER)·예비(RESERVE) 1명 (`fan_meeting_selections`) |
| Order | 결제 기회 1건. 당첨자는 추첨 때, 예비자는 승격 때 생긴다 (`fan_meeting_orders`) |
| 결제 기한 | `issued_at + 60분`. **`Order.paymentDeadline()` 한 메서드에서만 계산한다** |
| 보류 | Order `PAYMENT_REVIEW`. 결제 결과를 몰라 자리를 지키는 상태 |
| 승격 | 빈자리만큼 예비자를 순번대로 `PAYMENT_PENDING`으로 바꾸고 Order를 만드는 것 |
| 승격 마감 | `promotion_closes_at`. 이 시각 이후 승격 없음 |
| 야간 | Asia/Seoul 23:00부터 09:00 전까지(`[23:00, 09:00)`). 23:00:00은 야간이고 09:00:00은 야간이 아니다. 승격하지 않음 |
| 미완료 결제 재확인 작업 | 결제 모듈이 결제 결과를 모르는 시도(`UNKNOWN`, 오래된 `PROCESSING`)를 PG에 다시 물어 승인, 실패로 확정하는 일. 확정한 결과는 같은 시도로 팬미팅 Handler에 알려 준다. 보류는 이 작업으로만 풀린다(팬미팅은 기다린다) |
| 끝나지 않은 결제 시도 | 결과가 `READY`(시도만 생성) 또는 `UNKNOWN`인 시도 (실제 결제 모듈은 `PROCESSING`도 포함) |

## 3. 행사 생성

권한: ORGANIZER, ADMIN (6절). 만든 회원이 그 행사의 주최자(`organizer_id`)가 된다. 결과: `SCHEDULED`.

오픈 시각 공개 여부(`opens_at_public`, 필수): `true`면 예고 오픈(OPEN 전에도 상세에 `entryOpensAt` 공개), `false`면 게릴라 오픈(OPEN 전에는 `entryOpensAt`을 null로 준다).

검증(위반 시 400 `INVALID_FAN_MEETING_SETTINGS`, 메시지에 어긴 규칙):

- `winner_limit >= 1`, `reserve_limit >= 0`, `fee_amount >= 0`
- `entry_opens_at > now`
- `entry_closes_at = entry_opens_at + 10분` (입력받지 않음)
- `first_notice_scheduled_at <= entry_opens_at`
- `meeting_at >= entry_closes_at + 48시간`
- `promotion_closes_at` 미입력이면 `meeting_at - 24시간`
- `entry_closes_at + 2시간 <= promotion_closes_at <= meeting_at - 3시간`
- `entry_opens_at`은 30분 단위(UTC `:00:00`, `:30:00`). 게릴라 행사도 같다. perf 프로필에서만 끈다(7절)

오픈 시각 중복 금지(#808): 오픈 전·응모 중(`SCHEDULED`, `OPEN`) 행사끼리 같은 `entry_opens_at`을 쓸 수 없다. 어기면 409 `FAN_MEETING_OPEN_TIME_TAKEN`이다. 응모 기간이 10분 고정이라 30분 단위와 합치면 응모 기간이 겹치지 않는다. 취소한 행사의 시각은 다시 쓸 수 있다. 오류에는 겹친 행사의 ID, 제목, 시각을 넣지 않는다.

- 이 규칙 전에 만든 행사의 시각(30분 단위가 아니거나 같은 시각)은 바꾸지 않는다.
- 남은 위험: 하루 칸이 48개라 주최자가 칸마다 생성해 보면 게릴라 행사의 오픈 시각을 알아낼 수 있다. 중복을 막으면서 숨길 방법이 없어 받아들인다.


## 3.1. 공개 목록과 오픈 전 수정·취소

- 공개 목록은 로그인 없이 조회한다. page는 0부터, size 기본 20·최대 100이며 단일 status 필터를 받는다. 경매 목록의 페이지 방식(items, page, size, totalElements, totalPages)을 따른다. event_id 내림차순이다. 기본은 SCHEDULED·OPEN만 표시한다. 지난 행사는 status 필터로 조회하며 CANCELLED는 필터를 지정해도 목록에서 제외한다. 취소 행사 상세는 조회할 수 있다.
- 목록과 상세는 같은 도메인 메서드로 시각 공개를 판단한다. 게릴라 행사는 SCHEDULED·CANCELLED에서 entryOpensAt을 숨긴다. entryClosesAt은 OPEN에서만 공개한다.
- 수정은 PUT /api/organizer/fan-meetings/{eventId}에 생성과 같은 전체 본문을 보낸다. 본인 주최자 또는 ADMIN만 가능하다. 다른 주최자는 404 FAN_MEETING_NOT_FOUND이다.
- Event 배타 잠금 뒤 Clock 시각으로 기존 상태 SCHEDULED이며 기존 entry_opens_at보다 이전인지 확인한다. 위반은 409 FAN_MEETING_NOT_EDITABLE이다. 생성과 같은 검증을 적용해 새 설정을 저장하고 organizer_id·status는 보존한다. 검증 실패는 400 INVALID_FAN_MEETING_SETTINGS이며 DTO 형식 검증은 INVALID_REQUEST다.
- 오픈 시각을 바꿀 때만 30분 단위와 중복 금지(3절)를 본다. 오픈 시각이 그대로면 기존 행사가 규칙 전 시각이어도 수정할 수 있다.
- 취소는 POST /api/organizer/fan-meetings/{eventId}/cancel이다. 같은 권한·잠금·시각 조건으로 CANCELLED 전환하고 200을 반환한다. 이미 CANCELLED면 권한 확인 뒤 시각과 무관하게 200이다. 취소 사유 코드 BEFORE_OPEN과 실행 회원 ID는 로그에만 남긴다. 요청 본문·추가 컬럼은 없다.
- CANCELLED는 끝 상태다. 상세는 200이며 응모는 APPLICATION_WINDOW_CLOSED로 거절한다. Open Worker와 OPEN_MISSED 조회는 SCHEDULED만 처리하므로 취소 행사를 건드리지 않는다.

## 4. 정책 요약

| 영역 | 정책 |
|---|---|
| 응모 기간 | `[entry_opens_at, entry_closes_at)`, 10분 고정 |
| 열기 | Open Worker가 `entry_opens_at` 도달 시 `OPEN`. 서버가 멈췄다 돌아와 `entry_closes_at`까지 지났으면 열지 않고 `SCHEDULED`로 두고 오류 로그 `FANMEETING_OPEN_MISSED` (운영자 처리) |
| 마감 | Close Worker가 `CLOSED`로 바꾸며 DrawRun(`PENDING`, 새 seed) 생성 |
| 마감 판정 | **커밋 기준.** 공유 잠금 안에서 `now < entry_closes_at`을 확인했고 마감 Worker의 CLOSED 전환보다 먼저 커밋된 응모만 성공·추첨 후보. 서버 도착 시각으로 소급하지 않는다 |
| 응모 제한 | 회원·행사당 Application 1개. 취소(`WITHDRAWN`) 후 같은 행으로 재응모 |
| 가입 시각 자격 | 설정 ON이면 가입 시각(`users.created_at`) `>= first_notice_scheduled_at`인 회원은 응모 불가. 기본 OFF(7절) |
| 추첨 | HMAC-SHA256 순위 키 결정적 추첨. 앞에서 `winner_limit`명 WINNER, 다음 `reserve_limit`명 RESERVE. 탈퇴 회원은 계산 시 제외(응모 행은 유지). 최초 당첨도 잠금 뒤 시각 기준 `now + 60분 <= promotion_closes_at`일 때만 최종화. 초과 시 claim도 하지 않고 현재 상태 유지. claim 후 늦어지면 최종화 저장 없이 DRAWING 유지, `FANMEETING_DRAW_TOO_LATE` 오류 로그·지표를 서버마다 행사당 한 번 남기고 운영자 처리 |
| 결제 금액 | Order 생성 시점 `fee_amount` 스냅샷. 요청 본문의 금액·회원·기한은 무시 |
| 0원 주문 | 공통 결제를 거치지 않는다. 손님이 기한(60분) 안에 확정 API를 불러야 확정된다. 누르지 않으면 유료 주문처럼 만료되고 예비가 승격된다. 확정 전에는 포기할 수 있다 |
| 결제 기한 | `issued_at + 60분`. `approvedAt <= 기한`이면 기한 안(같으면 기한 안) |
| 결제 포기 | 결제 준비를 한 번도 요청하지 않은(`attempt_requested_at IS NULL`) `PENDING_PAYMENT` 주문만. 되돌리기 없음 |
| 결과 모름 | `UNKNOWN`은 실패로 처리하지 않고 보류(`PAYMENT_REVIEW`). 보류 중 자리는 만료되지 않고 넘어가지 않는다. 최종 결과는 결제 모듈이 같은 시도로 다시 알려 준다 |
| 만료 | 진행 중인 결제 시도가 없을 때만. 시도가 있으면 결제 모듈이 알려 주는 최종 실패(`onFailed`) 때 기한을 보고 만료한다. 결제 중인 주문을 팬미팅 시계만으로 만료하지 않는다 |
| 보류 장기화 | 30분 경과 시 경고 로그 1회(보류 회차당). 자동 확정·탈락 없음. 수동 처리는 P1 |
| 늦은 승인·금액 불일치 | 확정하지 않고 승인을 거절한다(`REFUND_PENDING`). 결제 모듈이 보상 취소하면 `REFUNDED` |
| 승격 | 빈자리만큼 예비 순번대로. 야간(23:00~09:00 Asia/Seoul) 금지, `now + 60분 <= promotion_closes_at`일 때만 |
| 승격 마감 기본값 | `meeting_at - 24시간` |
| 모집 완료 | 보류 0건이고 ① 확정 인원 `>= winner_limit` ② 예비·결제 대기 모두 0 ③ 승격 마감이 지났고 결제 대기 0 중 하나. 남은 예비는 `NOT_NEEDED`. 야간에도 판정한다. `REFUND_PENDING`은 완료를 막지 않는다 |
| 알림 | 알림함에 저장한다 (#683). 당첨, 승격, 기한 만료, 확인 중이던 결제의 확정·실패, 자동 환불 완료. 커밋 뒤에만 저장하고, 실패해도 추첨·결제를 되돌리지 않는다 ([알림 정책](../notification/README.md) 2절) |
| 개인 정보 | `random_seed`, `lease_token`, 다른 회원 정보는 응답·로그에 내보내지 않는다 |

## 5. 탈퇴 확인 `hasActiveParticipation(userId)` (`WithdrawalGuard`)

그 회원의 Order가 `PENDING_PAYMENT`, `PAYMENT_REVIEW`, `REFUND_PENDING`이거나, `PAID`이면서 해당 Event의 `meeting_at`이 아직 안 지났으면 `true`. 회원 모듈의 `WithdrawalGuard`로 구현해(`FanMeetingWithdrawalGuard`), 회원 탈퇴 때 `true`면 409 `MEMBER_HAS_ACTIVE_PARTICIPATION`으로 막는다.

알려진 틈: 탈퇴 확인(`false`)과 승격·추첨 최종화가 동시에 일어나면 탈퇴한 사람에게 주문이 생길 수 있다. 결제를 못 하므로 기한 뒤 만료 → 승격으로 처리된다(정원·자격 정합성 문제 없음, 자리만 늦게 참).

## 6. 주최자·관리자 권한

- `/api/organizer/**`(행사 생성)는 `role = ORGANIZER` 또는 `ADMIN`인 회원만 호출한다.
- `/api/admin/**`(summary)는 `role = ADMIN`만 호출한다.
- 역할은 인증 모듈의 보안 설정이 경로 단위로 막는다. 권한이 없으면 403 `FORBIDDEN`, 로그인하지 않았으면 401 `UNAUTHORIZED`이고, 형식은 팀 공통 오류 응답 `{code, message, details, traceId, timestamp}`다([인증 규칙](../../contracts/api/auth.md#인증-규칙)).
- 팬미팅 컨트롤러는 역할을 다시 검사하지 않는다. 로그인 회원 ID는 `@LoginMember Long userId`로 받는다.
- 주최자는 자기 행사(`organizer_id`)만 수정·취소한다. 다른 주최자의 행사 수정·취소는 404 `FAN_MEETING_NOT_FOUND`다. 주최자용 조회 API(P1)는 남의 행사를 404로 답하도록 서비스에서 확인한다. ADMIN은 모든 행사를 다룬다.

## 7. 설정값 (설정 파일)

| 설정 | 값 |
|---|---|
| Open/Close Worker | 1초 |
| Draw Worker | 5초 |
| 추첨 lease | 2분 |
| 만료 Worker | 1분 |
| 승격 Worker | 30초 |
| 결제 기한 | 60분 |
| 보류 경고 | 30분 |
| 야간 승격 중지 | 23:00~09:00 Asia/Seoul (23:00:00 포함, 09:00:00 제외) |
| 승격 마감 기본값 | `meeting_at - 24시간` |
| 일반 트랜잭션 timeout | 5초 |
| 추첨 최종화 timeout | 30초 |
| 응모 재시도 | 최대 3회, 10~50ms 무작위 대기 |
| 오픈 시각 30분 단위 (`restless.fanmeeting.open-slot.enabled`) | 기본 켬. perf 프로필만 끈다(측정 행사를 바로 열기 위해). 중복 금지는 끄지 않는다 |
| 가입 시각 검사 `restless.fanmeeting.eligibility.joined-at-check.enabled` | 기본 OFF. 가입 시각은 `users.created_at`(`MemberPort.joinedAt`). 시연·측정에서 켤지는 담당자가 정한다. 테스트 C21·C50은 ON으로 돌린다 |
