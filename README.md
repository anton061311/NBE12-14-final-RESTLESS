<div align="center">

# 🎤 FANQ

### 아티스트와 팬을 잇는 팬덤 이벤트 커머스 플랫폼

**FAN + QUEUE** | 티켓팅, 한정판 드롭, 실시간 경매, 팬미팅 추첨을 한 서비스에서

**팀 쉬고 싶지 않음 청년** | 프로그래머스 데브코스 백엔드 12기 14회차 최종 프로젝트

<br>

![Java](https://img.shields.io/badge/Java_21-007396?style=for-the-badge&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot_4.1-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)
![MySQL](https://img.shields.io/badge/MySQL_8-4479A1?style=for-the-badge&logo=mysql&logoColor=white)
![React](https://img.shields.io/badge/React-61DAFB?style=for-the-badge&logo=react&logoColor=black)
![Next.js](https://img.shields.io/badge/Next.js_16-000000?style=for-the-badge&logo=nextdotjs&logoColor=white)
![TypeScript](https://img.shields.io/badge/TypeScript-3178C6?style=for-the-badge&logo=typescript&logoColor=white)
<br>
![AWS](https://img.shields.io/badge/AWS_EC2_ASG_CloudFront-FF9900?style=for-the-badge&logo=amazonwebservices&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-2496ED?style=for-the-badge&logo=docker&logoColor=white)
![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=for-the-badge&logo=githubactions&logoColor=white)
![Toss Payments](https://img.shields.io/badge/Toss_Payments-0064FF?style=for-the-badge&logo=toss&logoColor=white)
![k6](https://img.shields.io/badge/k6-7D64FF?style=for-the-badge&logo=k6&logoColor=white)

<br>

[🧭 핵심 기능](#-핵심-기능) &nbsp;|&nbsp; [🏗️ 아키텍처](#️-아키텍처) &nbsp;|&nbsp; [🚀 실행 방법](#-실행-방법) &nbsp;|&nbsp; [📚 문서 지도](#-문서-지도) &nbsp;|&nbsp; [👥 팀원](#-팀원)

</div>

<br>

> [!NOTE]
> 한정판 드롭, 티켓팅, 경매, 팬미팅 추첨처럼 **짧은 시간에 요청이 몰리는 거래**를 다룹니다.
> 기술 목표는 동시 요청 속에서도 **재고, 좌석, 결제의 정합성**을 지키고, **처리량과 지연시간을 측정하며 개선**하는 것입니다.
> 측정 방법은 [성능 실험 계획](docs/testing/performance.md)에 있습니다.

<br>

## 🧭 핵심 기능

<table>
<tr>
<td width="50%" valign="top">

### 🛍️ 한정판 드롭

> **재고를 절대 초과 판매하지 않는다**

- 입장 제어로 동시에 구매하는 인원을 제한합니다
- 재고를 먼저 예약하고, 결제가 승인되면 확정합니다
- 재고 행을 여러 개로 나눠 잠금 경합을 줄입니다

📄 [drop 문서](docs/domains/drop/README.md)

</td>
<td width="50%" valign="top">

### 🎫 티켓팅

> **한 좌석에 주인은 한 명뿐이다**

- MySQL 행 잠금으로 좌석을 선점합니다
- 선점이 만료되면 좌석을 모두 반환합니다
- 티켓은 한 번만 발급합니다

📄 [ticketing 문서](docs/domains/ticketing/README.md)

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 🔨 경매

> **종료 시점의 낙찰자는 많아야 한 명이다**

- 입찰할 때 크레딧을 확보하고, 이전 최고 입찰의 크레딧은 해제합니다
- 종료 직전에 입찰이 들어오면 종료 시각을 늘립니다
- 경매 상태는 SSE로 실시간 전달합니다

📄 [auction 문서](docs/domains/auction/README.md)

</td>
<td width="50%" valign="top">

### 💌 팬미팅 추첨

> **확정 인원과 결제 대기 인원의 합이 정원을 넘지 않는다**

- 응모가 끝나면 재현 가능한 규칙으로 추첨합니다
- 결제 기한이 지나면 예비 당첨자를 승격합니다
- 정원이 모두 차면 모집을 끝냅니다

📄 [fanmeeting 문서](docs/domains/fanmeeting/README.md)

</td>
</tr>
</table>

### 💳 공통 결제

네 도메인은 회원, 인증, 주문, 결제 모듈을 함께 씁니다. 결제는 **토스페이먼츠 테스트 환경**에 연결했습니다.
PG 결과를 알 수 없으면 실패로 처리하지 않습니다. 대신 **미완료 결제 재확인 작업**이 나중에 결과를 맞춥니다.

<br>

## 🏗️ 아키텍처

배포 단위 하나 안에서 도메인마다 패키지와 데이터를 나누는 **모듈러 모놀리스**입니다.
다른 모듈의 저장소는 직접 쓰지 않고 그 모듈의 애플리케이션 서비스를 거칩니다. 이 경계는 **ArchUnit 테스트**가 검사합니다.

```mermaid
flowchart LR
    U([👤 사용자]) --> F[⚛️ React 프론트엔드]
    F -->|REST, SSE| APP

    subgraph APP[🍃 Spring Boot 애플리케이션]
        direction TB
        subgraph CORE[핵심 도메인]
            DROP[🛍️ drop]
            TICKET[🎫 ticketing, concert]
            AUCTION[🔨 auction, credit]
            FM[💌 fanmeeting]
        end
        subgraph SHARED[공통 모듈]
            AUTH[🔐 auth, member]
            ORDER[🧾 order]
            PAY[💳 payment]
            COMMON[🧩 common]
        end
        CORE --> SHARED
    end

    APP --> DB[(🐬 MySQL 8)]
    PAY -->|승인, 취소, 조회| PG[🏦 토스페이먼츠]

    classDef core fill:#EEF2FF,stroke:#6366F1,color:#1E1B4B
    classDef shared fill:#ECFDF5,stroke:#10B981,color:#064E3B
    classDef ext fill:#FFF7ED,stroke:#F97316,color:#7C2D12
    class DROP,TICKET,AUCTION,FM core
    class AUTH,ORDER,PAY,COMMON shared
    class DB,PG ext
```

### ☁️ 배포

```mermaid
flowchart LR
    U([👤 사용자]) --> CF[🌐 CloudFront]
    CF -->|화면| S3[🪣 S3 정적 프론트엔드]
    CF -->|/api| ALB[⚖️ ALB]
    ALB --> ASG[🖥️ ASG 앱 서버<br>Docker]
    ASG -->|DB VIP| DB[(🐬 EC2 MySQL)]
```

```mermaid
flowchart LR
    DEV[🌿 dev 브랜치 커밋] --> CI[⚙️ GitHub Actions<br>빌드와 테스트]
    CI --> IMG[📦 GHCR 이미지]
    IMG -->|perf/asg/deploy.sh| REF[🔄 instance refresh<br>새 서버가 뜬 뒤 옛 서버를 내림]
    REF --> ASG[🖥️ ASG 앱 서버]
    CI -->|frontend-deploy| S3[🪣 S3 업로드와<br>CloudFront 캐시 무효화]
```

- 백엔드 배포는 사람이 `perf/asg/deploy.sh <커밋 SHA>`로 합니다. 새 시작 템플릿 판을 만들고 instance refresh로 서버를 바꾸며, 실패하면 옛 판으로 되돌립니다.
- 프론트는 dev의 CI가 성공하면 워크플로가 S3에 올리고 CloudFront 캐시를 비웁니다.
- 평소 앱 대수는 서비스 전제로 1대입니다. 부트캠프 계정은 비용 예외로 0대(평일 9~18시, SSM `baseline` 0)이고, 행사 전에 용량 Lambda가 앱을 늘리고, 필요하면 DB 사양을 올립니다.
- 고정 EC2 한 대가 3분마다 이미지를 확인하던 자동 배포는 그 서버를 2026-12-01에 정리하면서 쓰지 않습니다(#672).

자세한 내용은 [아키텍처 개요](docs/architecture/overview.md), [ADR-0012 이벤트 시각 기반 확장](docs/decisions/0012-event-time-scaling.md), [ASG 배포](perf/asg/README.md), [프론트 배포](deploy/frontend/README.md)에 있습니다.

<br>

## 🛠️ 기술 스택

| 구분 | 기술 |
|---|---|
| 🍃 백엔드 | Java 21, Spring Boot 4.1, Spring Data JPA, Flyway, Gradle |
| 🐬 데이터베이스 | MySQL 8 |
| ⚛️ 프론트엔드 | Next.js, React, TypeScript |
| 💳 결제 | 토스페이먼츠 테스트 환경 |
| 🧪 테스트 | JUnit, Testcontainers, ArchUnit, k6 |
| ☁️ 인프라 | AWS EC2 Auto Scaling, ALB, EC2 MySQL, S3, CloudFront, Lambda, Docker, GitHub Actions, GHCR |

<br>

## 🚀 실행 방법

```bash
# 1. MySQL과 백엔드
cd backend && docker compose --profile dev up -d && ./gradlew bootRun

# 2. 프론트엔드, /api 요청은 localhost:8080으로 프록시
cd frontend && npm install && npm run dev

# 3. 빌드와 전체 테스트, CI와 같음
cd backend && ./gradlew build
```

> [!TIP]
> 환경 변수, 프로필, DB 초기화는 [CONTRIBUTING.md](CONTRIBUTING.md#로컬-실행)에 있습니다.

<br>

## 📚 문서 지도

[docs/README.md](docs/README.md)에서 시작합니다. 작업별로 읽을 문서가 정리돼 있습니다.

| | 문서 | 내용 |
|---|---|---|
| 📋 | [기획서](docs/product/proposal.md) | 서비스 의도, 사용자 시나리오, 범위, 일정 |
| 🧩 | [도메인 문서](docs/domains/) | 도메인별 정책, 불변식, 상태 머신, 트랜잭션 |
| 🗺️ | [통합 ERD](docs/architecture/erd.md) | 도메인 사이 테이블 연결 |
| 🔌 | [API 계약](docs/contracts/api/README.md) | API 목록과 공통 규칙 |
| 🧭 | [ADR](docs/decisions/) | 13개. 이벤트 처리, 공통 규약, 결제 모듈 경계, 요청 횟수 제한, 드롭 재고 분할, 드롭 대기실 Redis, 경매 실시간 전달, 좌석 조회 응답 캐시, 좌석 상태 응답 캐시, 티켓팅 대기열, 도메인별 동시 처리 상한, 이벤트 시각 기반 확장, 알림 |
| 🚨 | [장애 처리](docs/operations/failure-handling.md) | PG 장애, 결과 불명확, 재시도 |
| 🧪 | [테스트 전략](docs/testing/strategy.md) | 테스트 종류와 실행 명령 |

<details>
<summary>📁 디렉터리 구조</summary>

```text
.
├── CONTRIBUTING.md  # 브랜치, PR, 커밋 규칙, 로컬 실행
├── backend/         # Spring Boot 애플리케이션, 모듈마다 api, application, domain, infrastructure
├── frontend/        # Next.js (App Router), React, TypeScript
├── deploy/          # ec2: 고정 EC2 자동 배포(서버 정리로 지금 안 씀), frontend: S3와 CloudFront 배포
├── perf/            # 부하 테스트 시드와 k6 시나리오, 데모 ASG 배포(asg), 워밍업, DB 전환
└── docs/            # 설계 문서. 시작은 docs/README.md
```

루트 `AGENTS.md`, `CLAUDE.md`는 저장소에 두지 않는 개인 파일입니다([CONTRIBUTING.md](CONTRIBUTING.md#ai-결과물)).

</details>

<br>

## 👥 팀원

| 이름 | 핵심 도메인 | 공통 모듈, 그 밖의 역할 | 주요 작업 |
|---|---|---|---|
| **이태호**<br>[@anton061311](https://github.com/anton061311) | 🛍️ 한정판 드롭 | 주문, 결제, 배포, CI/CD | 재고 예약, 입장 대기열, 재고 행 분할, 미완료 결제 재확인 |
| **송혜민**<br>[@songfox00](https://github.com/songfox00) | 🎫 티켓팅 | 공연, 공연장 | 좌석 선점, 티켓 발급, 티켓 환불, 좌석 조회 성능 개선 |
| **천종원**<br>[@vvipia](https://github.com/vvipia) | 🔨 경매 | 크레딧, 알림 | 경매 등록과 입찰, SSE 실시간 상태, 크레딧 충전 |
| **홍승연**<br>[@GibGui](https://github.com/GibGui) | 💌 팬미팅 추첨 | 인증, 회원 | JWT 인증, 응모, 추첨, 예비 승격 |
