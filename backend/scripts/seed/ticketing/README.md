# 로컬 티켓팅 시드

로컬 개발용 공연장, 좌석 배치, 예시 공연과 회차를 만든다. 부하 테스트 데이터는 `perf/seed/`를 사용한다. 모든 가상 공연장과 공연은 실제 시설이나 공연과 무관하다.

## 실행

1. `backend/`에서 `PG_PROVIDER=fake ./gradlew bootRun`을 실행해 개발용 MySQL과 최신 Flyway 스키마를 준비한다. Java 21과 Docker가 필요하다.
2. 공통 로컬 시드의 주최자 `organizer001@fanq.com`(ID 901)이 있어야 한다. 기존 데이터가 있다면 공통 시드 재실행 시 DB 전체가 초기화되므로 주의한다.
3. 저장소 루트에서 다음 명령을 실행한다.

   ```bash
   bash backend/scripts/seed/ticketing/seed.sh
   ```

이 명령은 `backend/compose.yaml`의 로컬 개발 MySQL에만 적용한다. 별도 `DB_URL`로 실행한 앱에는 자동 적용되지 않는다. 출력된 공연·회차·좌석 ID를 사용하며 ID를 고정해 추측하지 않는다.

공통 시드 `bash backend/scripts/seed/seed.sh`도 같은 티켓팅 진입점을 호출한다. 공통 시드는 로컬 DB 전체를 비운 뒤 모든 도메인을 다시 채운다. 드롭 시드는 별도의 KSPO DOME과 NOVA:LINE 공연도 추가한다.

## 생성되는 데이터

| 공연장 | 좌석 배치 | 예시 공연 | 실행 직후 예매 상태 |
|---|---|---|---|
| 올림픽홀 참고 가상 공연장 | 반원형 100석, 3구역 | 별빛 아래 라이브 | 마감 |
| 서울 라이브 아레나 | 직사각형 500석, 2구역 | 윤슬 라이브: 우리들의 밤 | 예매 중 |
| 한강 라이브홀 | 전면 무대 1,000석, 10구역 | 소란한 계절 콘서트 | 예매 중 |
| 서해 아레나 | 반원형 5,000석, 26구역 | 루미너스 투어: 빛의 파도 | 예매 중 |
| 미래 돔 | 중앙 무대 10,000석, 75구역 | 오로라 월드투어: 인 더 라운드 | 예매 예정 |

예정 공연은 실행 2일 뒤 예매가 열리며, 예매 중 공연은 실행 6일 뒤 마감된다. 시간이 지나면 상태는 일정에 따라 바뀐다. 기본 100석은 VIP 20석 100,000원, R 80석 70,000원이며 대규모 배치는 R석 100,000원이다. 회원당 최대 4석을 선택할 수 있다.

기존 공연장과 배치는 조건에 맞으면 재사용한다. 100석 예시 공연은 실행할 때마다 추가되며, 대규모 예시 공연은 같은 배치와 제목의 공연이 있으면 재사용한다. 따라서 재실행 시 예매 일정이 새로 설정되지 않을 수 있다. 대규모 배치의 이전 버전은 보관 처리하며 기존 공연·회차·예약은 삭제하지 않는다. 두 적재 단계는 각각 별도로 커밋되므로 뒤 단계가 실패하면 앞 단계의 데이터는 남는다.

## 프론트 없이 확인하는 순서

Postman 또는 HTTP 클라이언트로 아래 순서대로 호출한다. 구매자는 기존 계정으로 로그인하거나 `POST /api/auth/signup`으로 가입한 뒤 `POST /api/auth/login`에서 accessToken을 받는다. 예매 중인 공연의 회차를 사용한다. 공연 샘플은 공통 로컬 시드의 주최자 ID 901을 참조한다. 공통 계정이 없는 DB라면 먼저 공통 로컬 시드를 준비해야 한다. 비밀번호·토큰을 Git에 저장하지 않는다.

1. `GET /api/concerts/{concertId}/performances`로 회차를 확인한다.
2. `GET /api/performances/{performanceId}/seats`에 Bearer 토큰을 붙여 좌석을 확인한다.
3. `POST /api/ticket-reservations`에 Bearer 토큰, 새 `Idempotency-Key`, 아래 본문을 보낸다. `seatIds`는 판매 좌석 ID이며 물리 좌석 ID가 아니다.

   ```json
   { "performanceId": 123, "seatIds": [456, 457] }
   ```

4. 선점 후 5분 이내에 `POST /api/ticket-reservations/{reservationId}/checkout`을 호출한다. 응답의 공통 `orderId`와 최초 `paymentExpiresAt`을 확인한다.
5. `POST /api/payments`에 Bearer 토큰, 새 `Idempotency-Key`, `{"payableType":"TICKET","payableId":예약ID}`를 보낸다.
6. **PG_PROVIDER=fake로 실행한 로컬 앱에서만** `POST /api/payments/confirm`에 아래 값을 보낸다. 기본 Fake PG는 승인 성공을 반환한다. 별도 실패율 설정이 있으면 그 설정을 따른다.

   ```json
   { "paymentKey": "local-fake-매번새로운값", "orderId": "결제준비응답의 pgOrderId", "amount": 200000 }
   ```

   `amount`는 예시를 복사하지 말고 준비 응답의 금액을 사용한다. 여기서 `orderId`는 checkout의 숫자 주문 ID가 아닌 **준비 응답의 pgOrderId**다. `paymentKey` 임의 생성은 Fake PG에서만 가능하다. 토스 테스트 환경에서는 결제창 인증으로 받은 값을 사용해야 한다.

7. `GET /api/orders/{공통orderId}`에서 PAID·APPROVED와 예약 연결을, `GET /api/tickets`에서 본인 발급 티켓을 확인한다. Bearer 토큰이 필요하다.

같은 키·내용으로 선점 요청을 재전송하면 같은 예약과 최초 기한이 유지된다. 다른 구매자로 같은 좌석을 선점하면 거절된다. 이 시드는 좌석 FK·공연장·회차·배치 관계를 그대로 지키며, 외래 키 검사나 업무 제약을 끄지 않는다.

## 반원형 배치 미리보기

프론트는 `frontend/`에서 수정하고 실행한다. `frontend/`에서 `npm run dev` 후 표시된 주소(기본 http://localhost:3000)의 `/performances/{performanceId}?max=4&concert={concertId}`를 연다. 로그인 후 기존 백엔드 API가 반환한 좌석 좌표·구역·열·번호·가격으로 배치를 표시한다. 백엔드 기본 주소는 `next.config.ts`의 http://localhost:8080이다.

DB 시드는 `backend/scripts/seed/ticketing/layout.json`을 사용하고, 프론트는 DB를 조회하는 API 응답을 사용하므로 별도 하드코딩 좌석 목록을 두지 않는다. 구역별 경계는 API 좌표를 감싸는 외곽선이며 공식 도면의 통로 경계가 아니다. 하단 구역 목록을 클릭하면 해당 구역을 강조·확대하고, 전체 보기로 돌아갈 수 있다. 구역 이동 시 선택 좌석을 유지하며 기존 선점·checkout·결제 흐름을 사용한다. 기존 FANQ 테마 토큰·그라데이션·카드·장바구니를 유지한다.

좌석 클릭만으로 DB 선점이 되지는 않는다. ‘이 좌석 잡기!’가 기존 선점 API를 호출한다. 잔여석은 API로 주기 갱신하며 선점 트랜잭션에서 최종 확인한다. 공식 좌석배치·구역명·좌석번호·시야와 구분해 안내한다. 구역은 위치(A/B/C), VIP/R은 가격 등급이며 서로 다른 개념이다.

기존 회차의 배치나 좌석은 덮어쓰지 않는다.
