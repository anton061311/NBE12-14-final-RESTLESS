# EC2에서 부하 테스트 준비

> 이 문서가 전제한 고정 배포 서버(fanq-server)는 2026-12-01에 정리했다(#672). 지금 데모 백엔드는 ASG `fanq-asg`이고 DB는 EC2 MySQL `fanq-db-ec2`다([perf/README 실행 환경](../README.md#실행-환경)).
> 아래는 그 고정 서버 기준 절차다. ASG 서버에 맞춘 절차는 아직 없다.

배포 서버를 테스트 시간에만 빌려 perf 프로필로 띄우던 절차다. [perf-ec2.sh](perf-ec2.sh)가 EC2 쪽 단계를 묶는다.
EC2 Instance Connect 브라우저 터미널에서 `~/restless` 저장소로 실행한다. 판정 회차의 k6는 같은 서브넷 EC2 부하 발생기에서 돌고, 노트북 k6는 축소 시드 진단에만 쓴다([부하 발생기 위치](../README.md#부하-발생기-위치)). 서버 자원은 CloudWatch로 본다.
명령별 설명과 도메인 순서, 팀원 SSH 계정으로 실행하는 법은 [RUNBOOK.md](RUNBOOK.md)에 있다.

- 비밀값은 EC2의 `/opt/restless/perf.env`에만 있다. 스크립트는 이 파일을 서버 안에서만 읽고 값을 출력하지 않는다.
- 시드는 EC2에서 돌린다. perf `JWT_SECRET`이 서버 밖으로 나가지 않는다. 부하 발생기에는 서명된 토큰 CSV만 옮긴다.
- 대상 DB는 `perf.env`의 `DB_URL`에서 읽는다. 이름이 `perf-`로 시작하지 않거나 prod가 들어 있으면 멈춘다.
- EC2에 `mysql` 클라이언트가 없으면 `mysql:8.4` 컨테이너의 클라이언트를 쓴다. 매번 컨테이너를 띄우므로 `sudo apt-get install -y mysql-client-core-8.0`을 권한다.

## 순서

0. 같은 서버와 DB를 쓰는 다른 도메인 담당자와 시간을 나눈다. 각자 `perf-` 접두어의 다른 DB를 쓰는지 확인한다.
1. 콘솔에서 EC2 CPU 크레딧을 무제한으로 바꾸고, CloudWatch `CPUCreditBalance` 시작값을 적는다.
   앱 서버와 DB 서버(EC2 MySQL)의 EC2 세부 모니터링(1분 간격)을 켠다. 끝나면 끈다.
2. 부하 발생기: `/etc/hosts`에 `<앱 IP> perf-app`을 둔다. 고정 데모 서버와 EIP는 12-01에 정리했다(#672). 측정할 인스턴스의 공인 IP를 콘솔에서 확인한다.
3. EC2: 저장소를 테스트할 브랜치로 맞추고 준비한다.

```bash
cd ~/restless && git fetch -q && git checkout <브랜치> && git pull -q
perf/ec2/perf-ec2.sh check                 # 프로필, DB 이름, 가짜 PG 값. 대기열이 true가 아니면 경고
perf/ec2/perf-ec2.sh create-db             # 처음 한 번
perf/ec2/perf-ec2.sh start sha-<12자리> --no-jfr # 자동 배포 멈춤, restless 중지, restless-perf 기동, Flyway 결과
perf/ec2/perf-ec2.sh stop-app
perf/ec2/perf-ec2.sh seed capacity         # 용량 측정은 capacity, 대표 판매는 sale, 스파이크는 base
perf/ec2/perf-ec2.sh serve-tokens          # 부하 발생기가 받으면 바로 끝난다
```

4. 부하 발생기: 토큰 묶음을 받는다. 8080은 보안 그룹에서 부하 발생기 IP에만 열려 있다.

```bash
mkdir -p perf/seed/out && curl -fo perf/seed/out/seed-out.tar.gz http://perf-app:8080/seed-out.tar.gz
tar -xzf perf/seed/out/seed-out.tar.gz -C perf/seed/out && rm perf/seed/out/seed-out.tar.gz
```

5. EC2: 앱을 다시 띄우고 측정 직전 잠금 누적값을 적는다. 앱 서버를 여러 대 띄우는 측정이면 `dbconns`로 DB 최대 연결 수가 서버 수 × 연결 풀(20)보다 넉넉한지 먼저 본다.

```bash
perf/ec2/perf-ec2.sh start sha-<같은 태그>
perf/ec2/perf-ec2.sh lockstats
perf/ec2/perf-ec2.sh dbconns   # 여러 대 측정일 때
```

6. 부하 발생기 사전 검사를 통과한 뒤 시나리오를 실행한다. 실행 뒤에는 k6 로그를 검사하고 판정 결과를 보고서에 넣는다. [부하 발생기 검사와 실행 명령](../../docs/testing/drop-performance-procedure.md#7-2-서버별-지표-수집과-k6)
7. 실행마다 EC2에서 `lockstats`와 `verify <scale>`을 실행한다. 드롭 불변식, 금액, FK 고아 행 검사는 0이어야 한다. `seed baseline` 검사는 부하 뒤에 실패하는 것이 정상이다. 드롭 `sale` 측정 뒤에는 그중 `hot drop untouched` 한 건만 실패해야 하고 그 밖의 실패는 정합성 위반이다.
   `start`의 JFR 기본값은 `settings=default`다. 진단에는 `--jfr-profile`(`settings=profile`, `stackdepth=256`), 끌 때는 `--no-jfr`를 쓴다. 켠 회차와 끈 회차, default 회차와 profile 회차의 성능 지표는 직접 비교하지 않는다. JFR을 켠 회차는 지표 수집과 `verify` 뒤 [JFR 수집 절차](../../docs/testing/drop-performance-procedure.md#7-4-jfr-켜기와-꺼내기)대로 종료하고 파일을 꺼낸 뒤 컨테이너를 교체하거나 정리한다.
8. 계정을 다 썼거나 스케일을 바꿀 때는 DB를 다시 만든다.

```bash
perf/ec2/perf-ec2.sh stop-app && perf/ec2/perf-ec2.sh reset-db
perf/ec2/perf-ec2.sh start sha-<태그> --no-jfr && perf/ec2/perf-ec2.sh stop-app   # Flyway
perf/ec2/perf-ec2.sh seed <scale> && perf/ec2/perf-ec2.sh serve-tokens
```

9. 끝나면 perf.env에서 실험용으로 바꾼 값을 되돌린다. 콘솔에서 CPU 크레딧을 표준으로 되돌리고 `CPUCreditBalance` 끝값을 적는다.
   [perf 전용 기간](../README.md#perf-전용-기간)에는 `finish`를 실행하지 않았다. 그 기간은 대상 고정 서버를 정리해 끝났다. `finish`는 고정 서버를 배포 컨테이너로 되돌리는 명령이라 지금은 대상이 없다.

```bash
perf/ec2/perf-ec2.sh finish
```

팀 계정의 ASG 대수와 DB `fanq-db-ec2`는 용량 Lambda가 켜고 끈다([ADR-0012](../../docs/decisions/0012-event-time-scaling.md)). 측정용으로 따로 띄운 서버는 오래 쓰지 않으면 앱 서버, DB 서버 순서로 중지한다.

## DB 프로브

[db-probe.sh](db-probe.sh)는 DB가 무엇을 하는지 앱 서버에서 보는 읽기 전용 수단이다. RDS 시절 콘솔 값과 Performance Insights를 쓸 수 없을 때를 위해 만들었고, EC2 MySQL에는 Performance Insights가 없다. `perf.env`를 읽으므로 EC2 소유자만 실행한다. 팀원 SSH 계정의 sudo 허용 목록에는 없다. `perf-ec2.sh`와 같이 `perf.env`를 읽고, DB 이름이 `perf-`로 시작하지 않거나 prod가 들어 있거나 프로필이 perf가 아니면 멈춘다. 비밀값은 출력하지 않는다. DB를 바꾸지 않는다.

```bash
perf/ec2/db-probe.sh status ~/probe-<날짜>-<측정>-before.txt   # 측정 전 전역 카운터
perf/ec2/db-probe.sh sample 420 ~/probe-<날짜>-<측정>-sample.txt   # 약 0.5초마다 실행 중인 SQL 표본. 워밍업, 유입, 관측 시간을 모두 덮게 초 수를 정한다 (기본 drop-sale은 약 400초). k6 시작 직전에 켠다
perf/ec2/db-probe.sh status ~/probe-<날짜>-<측정>-after.txt    # 측정 후. 전후 차이를 본다
```

- `status`는 커밋 수, redo fsync, 읽은 행 수, 잠금 대기 같은 누적 카운터다. DB 인스턴스 전체 값이므로 다른 테스트가 없을 때만 해석한다.
- `sample`은 연결 한 개로 `information_schema.PROCESSLIST`를 읽는다. 컬럼은 시각, 연결 ID, 경과 초, 상태, SQL 앞 160자다. poll마다 연결 ID 0인 `tick` 행이 한 줄 남아 poll 횟수를 센다. 몫은 실행 중인 SQL의 몫이고 CPU 시간 몫이 아니다.
- `sample`이 0이 아닌 값으로 끝나면 표본이 중간에 끊긴 것이다. 출력 파일의 `tick` 행 수로 어디까지 모였는지 본다.
- `PERF_ENV_FILE`로 env 파일 경로를, `MYSQL`로 mysql 명령을 바꿀 수 있다. `mysql`이 없으면 `mysql:8.4` 컨테이너를 쓴다.
- 서버를 두 대 쓰는 측정에서는 서버 1에서만 돌린다. 앱 서버 CPU를 조금 쓴다 ([실행 절차 7절](../../docs/testing/drop-performance-procedure.md#7-alb-멀티-인스턴스-측정)).

## 기록할 값

| 항목 | 위치 |
|---|---|
| 이미지 태그와 커밋 | `start` 출력 |
| 시드 스케일, 걸린 시간 | `seed` 출력 |
| Lock Wait | 측정 전후 `lockstats` 차이 (`Innodb_row_lock_waits`, `_time`) |
| 처리량, 오류율, 지연 | k6 요약과 웹 대시보드 리포트. 지연에는 왕복 지연이 섞이므로 테스트 전 왕복 지연을 같이 적는다 |
| 앱 서버 CPU | CloudWatch `CPUUtilization` (측정한 앱 인스턴스, 세부 모니터링 1분) |
| 앱 서버 CPU 크레딧 | CloudWatch `CPUCreditBalance` (측정한 앱 인스턴스) |
| 앱 서버 메모리 | CloudWatch 기본 지표에 없다. 테스트 중 앱 서버에서 `docker stats <앱 컨테이너>`로 본다 |
| DB CPU, 메모리 | CloudWatch `CPUUtilization`, `CPUCreditBalance` (fanq-db-ec2). 메모리는 CloudWatch 기본 지표에 없어 DB 호스트에서 본다 |
| 정합성 | `verify` 출력 |
