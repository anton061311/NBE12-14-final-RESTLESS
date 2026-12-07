# 경매 API

> 담당: 천종원
>
> 상태: IMPLEMENTED (1차 구현 기준). 정책은 [policy.md](../../domains/auction/policy.md)를 따른다.
>
> 관련 코드: `backend/src/main/java/com/restless/auction/api/`, `backend/src/main/java/com/restless/credit/api/`, `backend/src/main/java/com/restless/common/error/ErrorCode.java`
>
> 마지막 확인: 2026-12-07 (경매 시간 겹침 금지 추가와 구현 대조). 2026-12-01 (#316 크레딧 충전, #623 구매 내역과 환불, #624 모의 출금)

오류 응답 형식은 [README 공통 규칙 3](README.md#공통-규칙)을 따른다.

모든 경매 API는 로그인이 필요하다 (`Authorization: Bearer <accessToken>`). 토큰이 없으면 401 `UNAUTHORIZED`.

- 현재 구현: 목록·상세·결과 조회(`GET /api/auctions`, `/{auctionId}`, `/{auctionId}/result`)는 아직 `SecurityConfig` 공개 경로에 있어 토큰 없이도 응답한다. 공개 경로에서 빼는 작업은 인증 담당(홍승연)이 한다 ([policy.md](../../domains/auction/policy.md) 2절, 9절). 실시간 스트림, 입찰, 내 입찰, 지갑은 로그인이 필요하다.

> 현재 `SecurityConfig.PUBLIC_GET_PATHS`에 경매 조회 경로가 공개로 들어 있다. 공개 목록에서 빼는 작업은 인증 담당(홍승연)이 한다.

## 조회

| Method | Endpoint | 기능 | 구현 |
|---|---|---|---|
| GET | `/api/auctions?status=&page=&size=` | 목록. `status`는 `SCHEDULED`, `OPEN`, `CLOSED` | 구현 |
| GET | `/api/auctions/{auctionId}` | 상세: 물품, 현재 최고 입찰, 최소 입찰 가능 금액, 종료 시각, `revision` | 구현 |
| GET | `/api/auctions/{auctionId}/stream` | 실시간 상태 (SSE) | 구현 |
| GET | `/api/auctions/{auctionId}/result` | 종료 결과. 종료 전이면 404 `AUCTION_RESULT_NOT_FOUND` | 구현 |

입찰 전체 내역 API는 1차에서 제공하지 않는다. 입찰은 모두 저장하지만 화면에는 최고 입찰 하나만 보여 준다.

## 회원

| Method | Endpoint | 기능 | 구현 |
|---|---|---|---|
| POST | `/api/auctions/{auctionId}/bids` | 입찰. `Idempotency-Key` 헤더 필수 | 구현 |
| GET | `/api/me/bids?status=&page=&size=` | 내가 참여한 경매별 마지막 입찰, 입찰 상태(`HIGHEST`, `OUTBID`, `WON`), 경매 상태 | 구현 |
| GET | `/api/me/wallet` | 보유, 묶인, 사용 가능 크레딧 | 구현 |
| POST | `/api/me/credit-charges` | 크레딧 충전 주문 생성. 결제는 공통 결제 API로 한다. `Idempotency-Key` 헤더 필수 | 구현 |
| GET | `/api/me/credit-charges?page=&size=` | 구매 내역 (충전과 환불) | 구현 |
| POST | `/api/me/credit-withdrawals` | 모의 출금. ORGANIZER, ADMIN. `Idempotency-Key` 헤더 필수 | 구현 |

종료된 경매(`CLOSED`)에서 낙찰되지 못한 입찰은 `OUTBID`다. 화면은 이를 "낙찰 실패"로 표시한다.

### 크레딧 충전

PG 결제로 크레딧을 충전한다 (1원 = 1크레딧). 정책은 [policy.md](../../domains/auction/policy.md) 7.1절.

```http
POST /api/me/credit-charges
Idempotency-Key: 6f1c...
Content-Type: application/json

{ "amount": 50000 }
```

- `amount`: 필수 정수, 1,000 이상 1,000,000 이하, 1,000 단위. 소수(`1000.5`)도 400이다. 고정 상품(10,000 / 50,000 / 100,000)은 프론트의 바로가기일 뿐이다.
- `Idempotency-Key`: 필수, 공백만인 값을 제외한 1~64자. 범위는 회원별이다.
- 응답: 새로 만들면 201, 같은 키·같은 금액 재요청이면 200 (그사이 결제됐으면 `status`가 `PAID`).

```json
{
  "chargeId": 7,
  "amount": 50000,
  "status": "READY",
  "expiresAt": "2026-11-21T08:30:00Z",
  "payable": { "payableType": "CREDIT_CHARGE", "payableId": 7 }
}
```

| 경우 | 응답 |
|---|---|
| 금액 누락, 정수 아님, 범위 밖, 1,000 단위 아님 | 400 `INVALID_REQUEST` (`details.field = "amount"`) |
| `Idempotency-Key` 누락, 공백, 64자 초과 | 400 `INVALID_REQUEST` |
| 같은 키, 다른 금액 | 409 `IDEMPOTENCY_KEY_CONFLICT` |
| 토큰 없음 | 401 `UNAUTHORIZED` |

결제는 응답의 `payable`을 그대로 공통 결제 API에 넘긴다 ([payment.md](payment.md)).

```text
POST /api/payments          { "payableType": "CREDIT_CHARGE", "payableId": 7 } + Idempotency-Key
결제창 (dev·프론트는 Fake PG)
POST /api/payments/confirm  { "paymentKey": "...", "orderId": "<pgOrderId>", "amount": 50000 }
GET  /api/me/wallet         지급 확인
```

- 결제 준비 응답의 `orderName`은 `크레딧 50,000` 형식이고, `expiresAt`은 충전 주문의 결제 기한(생성 + 30분)이다.
- 승인(200)이면 같은 트랜잭션에서 지갑에 지급된다. 결과 불명확(202)이면 지급하지 않고, 미완료 결제 재확인 작업이 승인을 확인하면 그때 지급한다.

| 결제 API 응답 | 경우 |
|---|---|
| 409 `PAYMENT_WINDOW_EXPIRED` | 충전 주문 결제 기한(30분)이 지남. 새 충전 주문을 만든다 |
| 409 `PAYMENT_NOT_PAYABLE` | 이미 충전된 주문이거나 없는 주문 |
| 404 `PAYMENT_TARGET_NOT_FOUND` | 다른 회원의 충전 주문 |
| 409 `PAYMENT_UNDER_REVIEW` | 같은 충전 주문의 앞 결제 결과를 아직 모름 |

### 구매 내역과 환불

```http
GET /api/me/credit-charges?page=0&size=20
```

`PAID`, `REFUND_PENDING`, `REFUNDED`만 최근 결제 순으로 준다. `READY`는 주지 않는다.

```json
{
  "items": [
    {
      "chargeId": 7,
      "paymentId": 31,
      "amount": 50000,
      "status": "PAID",
      "paidAt": "2026-11-30T08:30:00Z",
      "refundable": false,
      "notRefundableReason": "CREDIT_ALREADY_USED"
    }
  ],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1
}
```

- `notRefundableReason`: `CREDIT_ALREADY_USED`(사용 가능 크레딧이 충전 금액보다 적음), `REFUND_IN_PROGRESS`, `ALREADY_REFUNDED`. 환불할 수 있으면 null이다.
- `refundable`은 조회 시점의 안내다. 최종 판단은 환불 요청이 한다.

환불은 공통 API를 쓴다 ([payment.md 손님 전액 환불](payment.md#손님-전액-환불)).

```http
POST /api/payments/{paymentId}/refunds
Idempotency-Key: ...

{ "reason": "사용자 요청" }
```

| 응답 | 경우 |
|---|---|
| 200 | 환불 완료 |
| 202 | 처리 중이거나 결과를 모름. 크레딧은 차감된 상태다 |
| 409 `PAYMENT_NOT_REFUNDABLE` (`details.reason = CREDIT_ALREADY_USED`) | 사용 가능 크레딧이 부족함 |
| 409 `PAYMENT_NOT_REFUNDABLE` (`details.reason = CHARGE_NOT_REFUNDABLE`) | 환불할 수 있는 충전 주문이 아님 |
| 409 `PAYMENT_REFUND_REJECTED` | PG 최종 거절. 크레딧은 복구됐다. 다시 요청할 때는 새 `Idempotency-Key`를 쓴다 |

### 모의 출금

실제 송금은 없다. 사용 가능 크레딧만 차감한다.

```http
POST /api/me/credit-withdrawals
Idempotency-Key: ...

{ "amount": 30000 }
```

- `amount`: 필수 정수, 1,000 이상. 새로 만들면 201, 같은 키·같은 금액이면 200.

```json
{ "withdrawalId": 3, "amount": 30000, "createdAt": "2026-11-30T09:00:00Z", "availableAmount": 20000 }
```

| 경우 | 응답 |
|---|---|
| 금액 누락, 정수 아님, 1,000 미만, 키 누락 | 400 `INVALID_REQUEST` |
| 사용 가능 크레딧 부족 | 409 `CREDIT_INSUFFICIENT` |
| 같은 키, 다른 금액 | 409 `IDEMPOTENCY_KEY_CONFLICT` |
| 일반 회원 | 403 `FORBIDDEN` |

`availableAmount`는 응답 시점의 사용 가능 크레딧이다. 재요청에서는 처음과 다를 수 있다.

## 주최자 (ORGANIZER, ADMIN)

| Method | Endpoint | 기능 | 조건 | 구현 |
|---|---|---|---|---|
| POST | `/api/auctions` | 등록 | | 구현 |
| PATCH | `/api/auctions/{auctionId}` | 수정 | 본인 경매(ADMIN 예외), 시작 전 | 구현 |
| DELETE | `/api/auctions/{auctionId}` | 삭제 | 본인 경매(ADMIN 예외), 시작 전 | 구현 |

USER가 이 API를 직접 호출하면 Security가 403 `FORBIDDEN`으로 막는다.

### 등록

```http
POST /api/auctions
Content-Type: application/json

{
  "title": "투어 사인 포스터 경매",
  "itemName": "사인 포스터",
  "itemDescription": "2026 투어 한정 친필 사인",
  "startingPriceAmount": 10000,
  "minimumIncrementAmount": 1000,
  "startsAt": "2026-11-20T10:00:00Z",
  "endsAt": "2026-11-20T11:00:00Z",
  "extensionDurationSeconds": 60,
  "imageUrl": "https://cdn.example.com/auctions/12.jpg"
}
```

- `extensionDurationSeconds`는 생략하면 60이고, 30 ~ 300만 받는다.
- `imageUrl`은 선택이고 대표 이미지 URL이다. 업로드 없이 URL 문자열만 `auction_images`에 `display_order = 0` 행 하나로 저장한다. 값이 있으면 500자 이하이고 `https://` 주소이거나 `/`로 시작하는 경로여야 한다. `//`로 시작하는 주소, `http://`, `javascript:` 같은 다른 형식과 공백, 역슬래시가 든 값은 400 `INVALID_REQUEST`다 (`details.fields.imageUrl`). 생략, null, 빈 문자열은 이미지 없음이고 화면이 기본 포스터를 보여 준다.
- 응답: 201 `{ "auctionId": 12 }`
- 다른 경매와 간격: 예정(`SCHEDULED`)·진행 중(`OPEN`)인 다른 경매와 앞뒤로 30분 이상 떨어져야 한다. 주최자와 관계없이 전체 경매 기준이고, 다른 경매의 종료는 연장이 반영된 `endsAt`으로 본다. `새 startsAt < 다른 endsAt + 30분` 이고 `다른 startsAt < 새 endsAt + 30분`이면 409 `AUCTION_SCHEDULE_CONFLICT`다. 정확히 30분 간격은 허용한다 ([policy.md 4.1절](../../domains/auction/policy.md#41-경매-시간-겹침-금지-2026-12-07)).
- 수정(PATCH)은 같은 필드를 **모두** 다시 받는다 (부분 수정 아님). 응답은 200과 상세 형식.
  `extensionDurationSeconds`를 빼면 기존 값을 유지하지 않고 60으로 바뀐다. 기존 값을 지키려면 함께 보낸다.
  `imageUrl`도 같다. 빼거나 null, 빈 문자열로 보내면 대표 이미지를 지운다. 이미지도 다른 항목처럼 시작 전에만 바꿀 수 있다.
  수정도 같은 간격 검사를 하고 자기 자신은 뺀다. `startsAt`, `endsAt`이 저장된 값과 같으면 검사하지 않는다 (이미 겹친 기존 경매의 다른 항목을 고칠 수 있게).
- 삭제(DELETE)는 204, 본문 없음.

## 목록

`GET /api/auctions?status=OPEN&page=0&size=20` (`page`는 0부터, `size`는 1 ~ 100, 기본 20)

```json
{
  "items": [
    { "auctionId": 12, "title": "투어 사인 포스터 경매", "itemName": "사인 포스터", "status": "OPEN",
      "startingPriceAmount": 10000, "startsAt": "2026-11-20T10:00:00Z", "endsAt": "2026-11-20T11:00:00Z",
      "imageUrl": "https://cdn.example.com/auctions/12.jpg" }
  ],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1
}
```

정렬: `OPEN`은 곧 끝나는 순, `SCHEDULED`는 곧 시작하는 순, `CLOSED`와 전체는 최근 순.

`imageUrl`은 대표 이미지 URL이고 없으면 `null`이다. 상세도 같은 필드를 준다.

목록은 서버에서 최대 1초 캐시한다. 새 경매, 상태, 종료 시각이 최대 1초 늦게 보일 수 있다.

## 상세

```json
{
  "auctionId": 12,
  "title": "투어 사인 포스터 경매",
  "itemName": "사인 포스터",
  "itemDescription": "2026 투어 한정 친필 사인",
  "sellerNickname": "주최사",
  "status": "OPEN",
  "startingPriceAmount": 10000,
  "minimumIncrementAmount": 1000,
  "highestBid": { "nickname": "팬123", "amount": 52000, "acceptedAt": "2026-11-20T10:29:59.120Z" },
  "minimumBidAmount": 53000,
  "startsAt": "2026-11-20T10:00:00Z",
  "endsAt": "2026-11-20T11:00:00Z",
  "extensionDurationSeconds": 60,
  "revision": 15,
  "serverTime": "2026-11-20T10:30:00Z",
  "imageUrl": "https://cdn.example.com/auctions/12.jpg"
}
```

- 입찰이 없으면 `highestBid`는 `null`이고 `minimumBidAmount`는 시작가다.
- `serverTime`은 클라이언트 남은 시간 표시용이다. 입찰 가능 여부는 서버가 판단한다.
- 상세는 서버에서 최대 1초 캐시한다. 입찰 수락, 시작, 종료, 수정, 삭제가 커밋되면 다음 조회부터 바로 반영한다. 경매 변경 이벤트가 없는 닉네임 변경은 최대 1초 늦게 보일 수 있다. `serverTime`은 캐시와 상관없이 응답 시각이다.

## 입찰

```http
POST /api/auctions/12/bids
Idempotency-Key: 3b1c0e7a-...
Content-Type: application/json

{ "amount": 53000 }
```

성공 201:

```json
{
  "bidId": 77,
  "auctionId": 12,
  "amount": 53000,
  "status": "HIGHEST",
  "acceptedAt": "2026-11-20T10:30:00.010Z",
  "endsAt": "2026-11-20T11:00:00Z"
}
```

- 같은 회원이 같은 `Idempotency-Key`로 같은 경매, 같은 금액을 다시 보내면 **처음 수락된 입찰을 현재 상태와 함께** 201로 돌려준다. `bidId`, `amount`, `acceptedAt`은 처음과 같고, `status`와 `endsAt`은 지금 값이다 (그사이 추월당했으면 `OUTBID`). 입찰, 크레딧 확보, 연장은 다시 하지 않는다.
- `Idempotency-Key`는 1 ~ 100자다. 없거나 비었거나 100자를 넘으면 400 `INVALID_REQUEST`.
- 같은 키로 다른 경매나 다른 금액을 보내면 409 `IDEMPOTENCY_KEY_CONFLICT`.
- 거절된 요청은 저장하지 않는다. 같은 키로 재시도하면 새 요청으로 다시 판단한다.

금액 부족 409:

```json
{
  "code": "BID_AMOUNT_TOO_LOW",
  "message": "최소 입찰 가능 금액보다 낮습니다.",
  "details": { "minimumBidAmount": 54000 }
}
```

몰림을 줄이려고 서버는 경매 상태 캐시로 금액 부족을 먼저 확인할 수 있다. 이때 `minimumBidAmount`는 최대 1초 전 값일 수 있다. 이 값으로 다시 입찰해도 서버가 최신 금액으로 다시 검증하므로, 더 높은 금액이 필요하면 다시 `BID_AMOUNT_TOO_LOW`를 받는다.

## 결과

`GET /api/auctions/12/result`

낙찰 200:

```json
{
  "auctionId": 12,
  "type": "SOLD",
  "winnerNickname": "팬123",
  "amount": 60000,
  "finalizedAt": "2026-11-20T11:00:01.020Z"
}
```

유찰 200:

```json
{ "auctionId": 12, "type": "UNSOLD", "finalizedAt": "2026-11-20T11:00:01.020Z" }
```

- 유찰이면 `winnerNickname`, `amount`를 보내지 않는다 (SSE의 `result`와 같다).
- `finalizedAt`은 종료 처리 시각이다. 종료 시각(`endsAt`)보다 스케줄러 지연만큼 늦을 수 있다.
- 경매가 없으면 404 `AUCTION_NOT_FOUND`, 아직 종료되지 않았으면 404 `AUCTION_RESULT_NOT_FOUND`.

## 내 입찰

`GET /api/me/bids?status=OUTBID&page=0&size=20` (`status`는 `HIGHEST`, `OUTBID`, `WON`이고 빼면 전체. `page`는 0부터, `size`는 1 ~ 100, 기본 20)

```json
{
  "items": [
    { "auctionId": 12, "title": "투어 사인 포스터 경매", "itemName": "사인 포스터",
      "auctionStatus": "OPEN", "endsAt": "2026-11-20T11:00:00Z",
      "bidId": 77, "amount": 53000, "status": "HIGHEST", "acceptedAt": "2026-11-20T10:30:00.010Z" }
  ],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1
}
```

- 경매마다 한 줄이다. 같은 경매에 여러 번 입찰했으면 내 마지막 입찰만 보인다.
- `status`는 그 입찰의 상태다 ([state-machines.md](../../domains/auction/state-machines.md) 2절). 그 경매의 마지막 입찰이 아니면 `OUTBID`, 마지막 입찰이면 경매가 `CLOSED`일 때 `WON`, 아니면 `HIGHEST`.
- 종료된 경매(`auctionStatus: CLOSED`)의 `OUTBID`는 화면에서 "낙찰 실패"로 표시한다.
- 정렬: 내 마지막 입찰이 최근인 경매부터.
- `status`가 위 세 값이 아니거나 `page`, `size`가 범위를 벗어나면 400 `INVALID_REQUEST`.

## 실시간 스트림 (SSE)

```http
GET /api/auctions/12/stream
Accept: text/event-stream
Authorization: Bearer <accessToken>
```

브라우저 기본 `EventSource`는 헤더를 붙일 수 없으므로, 프론트는 fetch 기반 SSE 클라이언트(예: `@microsoft/fetch-event-source`)를 쓴다. 토큰을 쿼리 문자열에 넣지 않는다.

서버는 연결 직후 현재 상태를 한 번 보내고, 이후 경매별로 변경을 모아 0.2초마다 최신 상태를 보낸다. 서버가 여러 대이면 다른 서버에서 처리된 변경은 최대 약 0.5초 더 늦게 온다 ([ADR-0007](../../decisions/0007-auction-stream-cross-server.md)). 메시지 형식과 순서 규칙(`revision`)은 같다.

```text
event: auction
id: 15
data: {"auctionId":12,"status":"OPEN","revision":15,
       "highestBid":{"nickname":"팬123","amount":52000,"acceptedAt":"..."},
       "minimumBidAmount":53000,"endsAt":"2026-11-20T11:00:00Z","result":null}
```

- `id`는 `revision`이다. 클라이언트는 받은 `revision`보다 작거나 같은 메시지를 무시한다.
- 종료되면 `status`가 `CLOSED`이고 `result`에 `{ "type": "SOLD", "winnerNickname": "...", "amount": 60000 }`(낙찰) 또는 `{ "type": "UNSOLD" }`(유찰)가 온다.
- 종료 상태(`CLOSED`)를 보낸 뒤 서버가 연결을 닫는다. 이미 종료된 경매에 연결하면 결과를 한 번 받고 닫힌다. 클라이언트는 `CLOSED`를 받았으면 다시 연결하지 않는다.
- 시작 전 경매가 수정되면 바뀐 상태를 보내고, 삭제되면 메시지 없이 연결을 닫는다.
- 연결이 끊기면 상세 API로 최신 상태를 받은 뒤 다시 연결한다. 서버는 연결을 최대 30분 유지한 뒤 닫는다.
- 연결할 때 경매가 없으면 404 `AUCTION_NOT_FOUND`(JSON), 토큰이 없으면 401이다.
- 서버 전체 연결 수가 상한(기본 6,000)에 닿으면 새 연결은 503 `AUCTION_STREAM_BUSY`(JSON)와 `Retry-After`(초, 기본 5)를 받는다. 이미 열린 연결은 그대로 받는다. 클라이언트는 그동안 상세 API로 가격을 보여 주고, `Retry-After` 뒤에 다시 연결한다.
- 서버는 15초마다 내용 없는 주석 줄(`:heartbeat`)을 보낸다. 떠난 연결을 정리하고 프록시가 조용한 연결을 끊지 않게 하려는 것이다. SSE 클라이언트는 주석을 메시지로 전달하지 않으므로 따로 처리할 것이 없다.
- 토큰은 연결할 때만 검사한다. 연결 중에 Access Token이 만료돼도 열린 연결은 유지되고, 다시 연결할 때는 유효한 토큰이 필요하다.

## 오류 코드

| 코드 | HTTP | 의미 |
|---|---|---|
| `AUCTION_NOT_FOUND` | 404 | 경매 없음 |
| `AUCTION_RESULT_NOT_FOUND` | 404 | 아직 종료되지 않아 결과 없음 |
| `AUCTION_NOT_OPEN` | 409 | 시작 전 |
| `AUCTION_CLOSED` | 409 | 종료 시각이 지남 |
| `AUCTION_FORBIDDEN` | 403 | 본인 경매가 아님 |
| `AUCTION_ALREADY_STARTED` | 409 | 시작된 경매는 수정·삭제 불가 |
| `AUCTION_SCHEDULE_CONFLICT` | 409 | 다른 경매와 시간이 겹침 (앞뒤 30분 간격 미만). 등록·수정 |
| `BID_AMOUNT_TOO_LOW` | 409 | 최소 입찰 가능 금액 미만. `details.minimumBidAmount` 포함 |
| `BID_BY_SELLER` | 409 | 판매자 본인 입찰 |
| `BID_ALREADY_HIGHEST` | 409 | 이미 현재 최고 입찰자 |
| `CREDIT_INSUFFICIENT` | 409 | 사용 가능 크레딧 부족 |
| `AUCTION_STREAM_BUSY` | 503 | 실시간 연결 수 상한 초과. `Retry-After` 초 뒤 다시 연결 |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | 같은 키로 다른 경매나 금액을 요청 |
| `INVALID_REQUEST` | 400 | 입력 검증 실패 (일정, 연장 시간 범위, 금액 등). 공통 코드 |
