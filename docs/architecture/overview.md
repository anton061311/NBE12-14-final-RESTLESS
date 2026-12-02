# 아키텍처 개요

## 1. 기술 결정 현황

| 영역 | 현재 결정 | 상태 |
|---|---|---|
| 애플리케이션 | Spring Boot 모듈러 모놀리스 | IMPLEMENTED |
| 언어 | Java 21, Spring Boot 4.1.x | IMPLEMENTED |
| 빌드 | Gradle 단일 모듈, 도메인별 패키지 | IMPLEMENTED |
| DB | MySQL 8, 모든 도메인 공통 ([ADR-0002](../decisions/0002-common-conventions.md)) | IMPLEMENTED |
| PostgreSQL | 비교 실험 후 판단 | EXPERIMENTAL |
| 구매 입장 제어 | MySQL | IMPLEMENTED |
| Redis 입장 제어 | 드롭 대기실을 MySQL과 비교했다(2026-11-28, [ADR-0006](../decisions/0006-drop-waiting-room-redis.md)). 합격 기준에 못 미쳐 MySQL을 유지한다. ADR-0006 상태는 결정 필요 | EXPERIMENTAL |
| 비즈니스 이벤트 | Spring Event Listener ([ADR-0001](../decisions/0001-event-handling.md)). 드롭도 커밋 뒤 리스너로 후속 작업을 한다 | IMPLEMENTED |
| Outbox, Kafka | ADR-0001 재검토 조건 충족 시 검토 | DEFERRED |
| PG | 토스페이먼츠 테스트 | IMPLEMENTED |
| 테스트 | JUnit 5, Testcontainers, k6 | IMPLEMENTED |
| 백엔드 배포 | ASG `fanq-asg` + ALB, 서버마다 Docker. instance refresh로 배포 ([perf/asg](../../perf/asg/README.md)) | IMPLEMENTED |
| DB 배포 | EC2 MySQL `fanq-db-ec2`(평소 t3.small). 앱은 DB VIP로 붙는다. RDS는 2026-11-29에 지웠다 | IMPLEMENTED |
| 프론트 배포 | S3 + CloudFront, Next 정적 내보내기, dev CI 성공 뒤 자동 배포 ([deploy/frontend](../../deploy/frontend/README.md)) | IMPLEMENTED |
| 다중 서버 | ASG로 평소 대수를 두고 행사 전에 늘린다. 채택 ([ADR-0012](../decisions/0012-event-time-scaling.md)) | IMPLEMENTED |
| 티켓팅 대기열 | 설정 플래그 뒤 구현, 측정 뒤 채택 ([ADR-0010](../decisions/0010-ticketing-waiting-room.md)) | EXPERIMENTAL |
| 도메인별 동시 처리 상한 | 코드 기본은 꺼짐. 데모 ASG user-data가 켠다 ([ADR-0011](../decisions/0011-domain-concurrency-limit.md)) | PROPOSED |
| 요청 횟수 제한 | 앱 인터셉터와 서버 메모리 고정 창 카운터. 서버가 2대 이상이면 한도가 서버별로 나뉜다 ([ADR-0004](../decisions/0004-request-rate-limit.md)) | IMPLEMENTED |
| 실시간 경매 | SSE (서버 → 클라이언트). 입찰은 일반 POST ([경매 정책 8절](../domains/auction/policy.md)) | IMPLEMENTED |
| 알림 | 커밋 뒤 전용 스레드 저장, 화면은 60초마다 안 읽은 개수 조회 ([ADR-0013](../decisions/0013-notification.md)). 경매, 크레딧, 팬미팅, 티켓팅, 드롭 연결 | IMPLEMENTED |
| 팬 채팅 | MVP 제외 | DEFERRED |

모듈러 모놀리스의 핵심은 배포 단위 하나 안에서 도메인 소유권과 의존성을 명확히 나누는 것이다.

## 2. 패키지 구조와 규칙

```text
backend/src/main/java/com/restless/
├── auth/ member/
├── fanmeeting/ ticketing/ auction/ credit/ notification/
├── concert/
├── drop/
│   ├── api/            # Controller
│   ├── application/    # 유스케이스, 트랜잭션 경계, 입장 제어·만료 작업, 결제 Handler, DTO(dto/)
│   ├── domain/         # 엔티티, 상태 전이
│   └── infrastructure/ # Repository
├── order/ payment/
├── statistics/
└── common/
```

1. 각 도메인은 자기 비즈니스 규칙과 영속성을 책임진다.
2. 다른 도메인의 Repository를 직접 참조하지 않는다.
3. 결제와 도메인 상태를 한 DB 트랜잭션에서 바꿀 때는 결제 모듈이 트랜잭션을 열고 도메인의 `PaymentResultHandler`를 동기 호출한다 ([ADR-0003](../decisions/0003-payment-module-boundary.md)). 주문은 도메인이 `OrderService`로 같은 트랜잭션 안에서 만들고 바꾼다. 별도 Coordinator는 두지 않는다. 주문 상세는 두 가지 읽기 연결을 쓴다. 결제 대상은 도메인이 `order.application.OrderPayableResolver`를 구현해 알려 준다. 최근 결제는 결제 모듈의 `PaymentLookup`으로만 읽는다. 주문 모듈이 결제 모듈에서 쓸 수 있는 타입은 이것 하나다 (ArchUnit `OwnedModuleBoundaryTest`, #114).
4. 입장 제어는 MySQL 구현으로 시작한다. Redis로 바꿀 때 구매 로직이 유지되도록 경계를 두되, 필요 이상으로 추상화하지 않는다.
5. 후속 작업 리스너는 그 기능을 소유한 모듈에 둔다.
6. Lombok은 `@Getter`, `@NoArgsConstructor(access = AccessLevel.PROTECTED)`, `@RequiredArgsConstructor`만 쓴다. `@Setter`, `@Data`는 쓰지 않는다. 상태 변경은 의도가 드러나는 메서드로 한다 (예: `reserve()`, `confirm()`).
7. 공통 오류 처리는 `common/error`에 둔다.

## 3. AWS 배포 (IMPLEMENTED)

```text
Client → CloudFront (HTTPS)
  ├── 화면 → S3 정적 프론트엔드 (Next 정적 내보내기)
  └── /api/* → ALB → ASG fanq-asg 앱 서버 (Spring Boot, Docker) → DB VIP → EC2 MySQL fanq-db-ec2
Spring Boot → 결제 PG (데모 ASG는 가짜 PG)
```

- 프론트는 정적 내보내기(`output: "export"`)로 만들어 S3에 올린다. SSR은 쓰지 않는다 ([deploy/frontend](../../deploy/frontend/README.md)).
- 사용자 HTTPS는 CloudFront가 받는다. CloudFront가 화면과 `/api/*`를 한 출처로 묶으므로 백엔드에 CORS를 두지 않는다. ALB 보안 그룹은 80에 CloudFront 출처 접두사 목록을 허용한다.
- DB를 인터넷에 공개하지 않는다.
- 재고, 결제, 인증 API는 캐시 대상이 아니다.
- 평소 앱 대수는 서비스 전제로 1대다. 부트캠프 계정은 비용 예외로 0대(평일 9~18시, SSM `baseline` 0)다. 행사 전에 용량 Lambda가 앱을 늘리고, 필요하면 DB 사양을 올린다 ([ADR-0012](../decisions/0012-event-time-scaling.md)).
- 백엔드 이미지는 `backend/Dockerfile`로 만든다. dev에서 CI가 통과한 커밋을 `.github/workflows/backend-image.yml`이 amd64로 빌드해 GHCR `nbe12-14-final-restless-backend`에 `sha-<커밋 12자리>` 태그로 올린다. `dev` 태그는 그 커밋이 아직 dev의 최신 커밋일 때만 옮긴다. 늦게 끝난 옛 커밋이 최신 이미지를 덮어쓰지 않게 하기 위해서다. 다른 브랜치는 수동 실행으로 sha 태그만 만든다.
- 백엔드 배포는 사람이 `perf/asg/deploy.sh <커밋 SHA>`로 한다. 새 시작 템플릿 판을 만들고 instance refresh(최소 정상 100%, 최대 200%)로 서버를 바꾼다. 실패하면 옛 판으로 되돌린다 ([perf/asg](../../perf/asg/README.md)).
- 고정 EC2가 3분마다 `:dev` 이미지를 확인하던 자동 배포([deploy/ec2](../../deploy/ec2/README.md))는 그 서버를 2026-12-01에 정리해(#672) 지금 쓰지 않는다.

### 실행 환경 구분

| 구분 | Spring 프로필 | compose 프로필 | DB |
|---|---|---|---|
| 로컬 개발 | `dev` (기본값) | `dev`: `mysql` 서비스 | 로컬 Docker MySQL |
| 데모 (ASG) | AMI의 `/opt/restless/perf.env` 값. 가짜 PG | 없음. user-data가 `docker run`으로 띄운다 | EC2 MySQL, 스키마 `perf-bucket16-h` |
| 배포 (`prod`) | `prod` | `prod`: `app` 서비스 | 지금 이 구성으로 띄운 서버는 없다 |
| 부하 테스트 | `perf` | 없음 | EC2 MySQL의 `perf-` 스키마 |

- `prod` 설정 값은 환경변수로만 주입하고 기본값을 두지 않는다. 값이 빠지면 기동이 실패한다.
- `perf`는 `prod`처럼 환경변수로만 값을 받는다. 다른 점은 가짜 PG를 쓰고 관리 포트(기본 8081)에 `/actuator/prometheus`와 health를 여는 것이다. 가짜 PG가 아니면 기동이 실패한다 (`PerfProfilePgGuard`).
- `prod` compose의 앱 컨테이너는 `127.0.0.1:8080`으로만 연다. ASG 서버는 앱 컨테이너를 host 네트워크로 띄우고 ALB 뒤에 둔다.
- 필수 값 검사는 compose(`${VAR:?}`)가 아니라 `application-prod.yml`이 맡는다. compose는 꺼진 프로필의 서비스까지 변수를 검사하므로, compose에 필수 표기를 쓰면 `dev` 실행도 실패한다.
- 백엔드 `Dockerfile`은 `backend/Dockerfile`에 있다. `prod` compose 프로필은 `APP_IMAGE`로 받은 이미지를 띄운다.

## 4. 수평 확장 (IMPLEMENTED)

다중 서버는 [ADR-0012](../decisions/0012-event-time-scaling.md)로 채택했다. ASG 하나에 앱 서버를 두고, 행사 시각에 맞춰 리드 타임만큼 앞서 늘린다. 드롭 행사가 있으면 4대다. 새 서버는 수명 주기 훅 안에서 워밍업한 뒤 ALB에 붙는다. 평소 대수, 리드 타임, DB 이벤트 스케일업, 장애 실험 결과는 그 ADR에 있다.

서버가 여러 대일 때 따로 다룬 것: 요청 횟수 제한은 서버별 한도다([ADR-0004](../decisions/0004-request-rate-limit.md)). 경매 실시간 전달(SSE)은 DB의 revision 확인으로 서버 사이를 잇는다([ADR-0007](../decisions/0007-auction-stream-cross-server.md)). 전체 DB 연결 수는 서버 수와 연결 풀 크기로 본다.
