# 데모 ASG 배포

데모 백엔드는 ASG `fanq-asg`의 서버가 맡는다([ADR-0012](../../docs/decisions/0012-event-time-scaling.md)). 이 폴더는 시작 템플릿 user-data 원본과 무중단 배포 스크립트다(#682).
평소 앱 대수는 서비스 전제 1대, 부트캠프 비용 예외 0대(평일 9~18시, SSM `baseline` 0)다. 행사 전에 용량 Lambda가 늘린다.

| 파일 | 하는 일 |
|---|---|
| `user-data.sh` | user-data 원본. 수명 주기 훅 대기 안에서 앱을 띄우고 [워밍업](../warmup/README.md) 뒤 CONTINUE한다. 이미지와 워밍업 파일 자리는 비어 있다 |
| `build-user-data.sh <이미지> <출력>` | 원본을 채워 user-data와 gzip 사본을 만든다. 시작 템플릿 상한 16KB를 gzip 크기로 검사한다 |
| `deploy.sh <dev 커밋 SHA> [--dry-run]` | 새 시작 템플릿 판을 만들고 instance refresh로 서버를 바꾼다 |
| `probe.sh <초> <출력.tsv>` | 배포 중 데모 중단을 잰다. `BASE_URL`의 공개 목록 네 개를 차례로 부른다(12-01 시험에서 평균 0.41초 간격) |

## user-data가 넣는 앱 설정

user-data는 AMI의 `/opt/restless/perf.env`를 바탕으로 앱 설정을 만든다. 아래 값은 저장소 원본 기준이다. 배포된 시작 템플릿 판의 실제 값은 이 문서에서 확인하지 않았다.

- DB 주소를 DB VIP(10.0.8.50)로, 스키마를 `perf-bucket16-h`로 바꾼다. 앱이 떠 있는 날 DB를 바꿀 때 VIP만 옮긴다([db-switchover](../db-switchover/README.md)).
- 가짜 PG를 쓴다(`PG_PROVIDER=fake`, 승인 지연 300ms, 거절, unknown, 유실 비율 0).
- 대기열 필수(`RESTLESS_DROP_QUEUE_REQUIRED=true`)와 대기열 스케줄러를 켠다.
- 공통 동시 처리 상한을 켠다(`RESTLESS_CONCURRENCY_ENABLED=true`, [ADR-0011](../../docs/decisions/0011-domain-concurrency-limit.md)). 코드 기본값은 꺼짐(`application.yml`)이라 데모 ASG 서버만 상한을 켠 채 돈다.
- 연결 풀 20, Tomcat 연결과 경매 스트림 상한 같은 나머지 값은 통합 부하 측정과 같다. 전체 목록은 `user-data.sh`에 있다.

## 배포

```bash
perf/asg/deploy.sh <dev 커밋 SHA> --dry-run   # 확인만
perf/asg/deploy.sh <dev 커밋 SHA>
```

- 그 커밋의 Backend image 워크플로가 성공했는지 먼저 본다. 이미지 태그는 `sha-<12자>`다.
- 지금 ASG가 쓰는 시작 템플릿 판에서 user-data만 바꾼 새 판을 만든다.
- instance refresh는 최소 정상 100%, 최대 200%다. 새 서버가 먼저 뜨고, 훅 안 워밍업이 끝나 InService가 된 뒤 옛 서버를 내린다. 데모가 서버 없이 비는 순간이 없게 하려는 값이다.
- 실패하면 AWS가 옛 판으로 되돌린다(AutoRollback). 45분 안에 끝나지 않으면 스크립트가 되돌리기를 요청한다.
- 대수가 0이면 판만 바뀌고 다음에 뜨는 서버부터 새 이미지를 쓴다.
- 용량 Lambda 일정이 켜져 있으면 배포 중 대수가 바뀔 수 있어 멈춘다. SSM `/fanq/asg/schedule`에 지금부터 15분 넘게 이어지는 freeze가 있으면 통과한다. 그래도 계속하려면 `ALLOW_CAPACITY_SCHEDULE=1`.
- 판매 직전에는 배포하지 않는다([판매 전 JVM 예열](../../docs/testing/jvm-warmup.md)).

## 손으로 되돌리기

```bash
aws autoscaling update-auto-scaling-group --auto-scaling-group-name fanq-asg --launch-template LaunchTemplateName=fanq-asg-lt,Version=<이전 판>
aws autoscaling start-instance-refresh --auto-scaling-group-name fanq-asg --preferences '{"MinHealthyPercentage":100,"MaxHealthyPercentage":200}'
```
