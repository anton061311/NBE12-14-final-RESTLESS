# EC2 부하 테스트 런북

EC2 담당자는 `~/restless`에서 `perf/ec2/perf-ec2.sh <명령>`으로 실행한다. 팀원은 각자 계정으로 SSH 접속해 `$R <명령>`으로 실행한다. 팀원용 절차는 [팀원 계정으로 실행](#팀원-계정으로-실행)에 있다.
이 런북은 고정 배포 서버 기준이다. 그 서버는 2026-12-01에 정리했고(#672), 2026-11-18부터 이어진 perf 전용 기간도 함께 끝났다 ([perf 전용 기간](../README.md#perf-전용-기간)). 지금 데모 백엔드는 ASG `fanq-asg`이고 DB는 EC2 MySQL `fanq-db-ec2`다. ASG 서버에 맞춘 런북은 아직 없다.

## 팀원 계정으로 실행

팀원 계정 이름은 `perf-<성>`이다. root 권한은 없고 아래 명령만 허용된다.

| 하는 일 | 명령 |
|---|---|
| 스크립트 실행 | `$R <명령>` |
| perf.env 수정 | `sudoedit /opt/restless/perf.env` |
| 서버 저장소 갱신 | `sudo -u ubuntu git -C /home/ubuntu/restless pull --ff-only` |
| 토큰 묶음 읽기 | `sudo -u ubuntu cat /home/ubuntu/restless/.ai-output/perf-tokens/seed-out.tar.gz` |
| 티켓팅 시드와 검증 | `$T seed`, `$T verify <공연ID>` |
| perf 서버 로그 | `$R logs <시작 UTC> <종료 UTC>` |
| perf 컨테이너 이미지와 재시작 상태 | `$R status` |
| perf 컨테이너 TCP listen 큐 넘침 누적값 | `$R tcpstats` |
| DB 최대 연결 수와 현재 연결 수 | `$R dbconns` |
| 서버 안에서 지표 수집 | `$R sample <초> [간격 초]` |
| 서버 안에서 전체 지표 한 번 | `$R prom` |

`$R`은 `sudo -u ubuntu /home/ubuntu/restless/perf/ec2/perf-ec2.sh`, `$T`는 `sudo -u ubuntu /home/ubuntu/restless/perf/seed/ticketing.sh`이다. 접속하면 자동으로 잡히므로 직접 입력하지 않는다.
`perf/seed/ticketing.sh verify 1`은 `$T verify 1`로 쓴다. `$R verify`는 스케일을 받는 다른 검증이다.
로그 시간은 `YYYY-MM-DDTHH:MM:SSZ` 형식의 UTC로 입력한다. 예: `$R logs 2026-11-25T07:42:20Z 2026-11-25T07:47:00Z`. 해당 기간의 마지막 최대 10,000줄을 출력한다. 예외 메시지에 행 값이나 DB 호스트명이 들어갈 수 있으므로 공유 전 확인한다. `$R status`는 환경변수 없이 이미지, revision, 컨테이너 상태, 종료 코드, 재시작 횟수, OOM 여부와 시작 시각만 출력한다.
`$R tcpstats`는 컨테이너 네트워크 공간의 `ListenOverflows`, `ListenDrops`, SYN cookie 누적값과 listen 큐 관련 커널 설정만 출력한다. 8080 listen 소켓은 컨테이너 안에 있어 호스트의 `nstat`에는 잡히지 않는다. 측정 직전과 직후에 실행해 차이를 본다. 앱 로그 없이 `connection reset by peer`가 나면 이 값이 늘었는지 먼저 본다.

노트북에서 로그를 파일로 받으려면 전체 경로를 사용한다. `$R`은 비대화형 SSH에서 설정되지 않을 수 있다.

```bash
ssh fanq-perf 'sudo -u ubuntu /home/ubuntu/restless/perf/ec2/perf-ec2.sh logs 2026-11-25T07:42:20Z 2026-11-25T07:47:00Z' > perf-app.log
```
저장소는 `/home/ubuntu/restless` 하나뿐이고 팀원은 `cd`로 들어갈 수 없다. 들어갈 필요도 없다.

### 처음 한 번

노트북에서 키를 만들고 공개키 한 줄을 EC2 담당자에게 보낸다. 개인키 `~/.ssh/fanq-perf`는 보내지 않는다.

```bash
ssh-keygen -t ed25519 -f ~/.ssh/fanq-perf -C "<이름>"
cat ~/.ssh/fanq-perf.pub
```

`~/.ssh/config` 파일 맨 아래에 추가한다. 폴더가 아니라 파일이다. Windows는 `C:\Users\<사용자>\.ssh\config`이고 `.txt`가 붙으면 안 된다.

```
Host fanq-perf
  HostName <앱 IP>
  User perf-<본인>
  IdentityFile ~/.ssh/fanq-perf
```

고정 서버와 EIP는 12-01에 정리했다(#672). `<앱 IP>`는 측정할 인스턴스의 공인 IP로 바꾼다. 인스턴스를 다시 띄우면 IP가 바뀐다.

`ssh fanq-perf`로 접속해 `$R check`를 실행한다. `profile=perf db=perf-restless`가 나오면 준비가 끝났다.

### 매번 테스트할 때

1. 채널에 시작을 알린다. 다른 사람이 쓰는 중이면 기다린다. 서버와 DB가 하나라 동시에 하면 결과가 섞이고 서로의 테스트가 깨진다.
2. 서버 준비. `ssh fanq-perf`로 접속한 뒤 실행한다.

```bash
sudo -u ubuntu git -C /home/ubuntu/restless pull --ff-only
sudoedit /opt/restless/perf.env          # 필요한 값만 수정
$R check
$R stop-app; $R reset-db                 # DB 이름 입력
$R start sha-<태그> --no-jfr && $R stop-app
$R seed <스케일>
```

3. 토큰 받기. 노트북 저장소 폴더에서 실행한다.

```bash
mkdir -p perf/seed/out
ssh fanq-perf 'sudo -u ubuntu cat /home/ubuntu/restless/.ai-output/perf-tokens/seed-out.tar.gz' > perf/seed/out/seed-out.tar.gz
tar -xzf perf/seed/out/seed-out.tar.gz -C perf/seed/out && rm perf/seed/out/seed-out.tar.gz
```

4. 측정. 시작 시각과 종료 시각을 채널에 남긴다. EC2 담당자가 그 구간으로 CloudWatch 리포트를 뽑아 준다.

```bash
$R start sha-<태그> && $R lockstats      # 서버, 측정 전 값
# 부하 발생기에서 사전 검사를 통과한 뒤 k6 실행. 판정 회차는 같은 서브넷 EC2, 노트북은 진단만
$R lockstats                             # 서버, 측정 후 값
$R verify <스케일>                       # 서버
```

[부하 발생기 검사와 실행 명령](../../docs/testing/drop-performance-procedure.md#7-2-서버별-지표-수집과-k6)을 따라 k6 로그 판정을 보고서에 넣는다.

5. 인계. `sudoedit /opt/restless/perf.env`로 바꾼 값을 되돌리고 `$R check`를 실행한 뒤 채널에 끝을 알린다.

같은 조건으로 한 번 더 재려면 2번의 `stop-app; reset-db`부터 다시 한다. `finish`는 실행하지 않는다.

### 아래 런북 명령을 바꿔 쓰는 법

| 런북 | 팀원 |
|---|---|
| `cd ~/restless` | 쓰지 않는다 |
| `perf/ec2/perf-ec2.sh <명령>` | `$R <명령>` |
| `perf/seed/ticketing.sh <명령>` | `$T <명령>` |
| `sudo vi /opt/restless/perf.env` | `sudoedit /opt/restless/perf.env` |
| `git pull -q` | `sudo -u ubuntu git -C /home/ubuntu/restless pull --ff-only` |
| `serve-tokens`와 curl | 3번의 `ssh fanq-perf '...'` |

### 자주 막히는 곳

- `-u: command not found`: 메신저에서 복사한 `R=...` 줄의 따옴표가 바뀌었다. `R=...`는 입력하지 않는다. `exit` 후 다시 접속한다.
- `sudo su`나 다른 sudo 명령이 비밀번호를 묻는다: 허용되지 않은 명령이다. 계정에 비밀번호가 없어 통과할 수 없다. 위 표의 명령으로 바꾼다.
- `cd ~/restless`에서 No such file: 팀원 홈에는 저장소가 없다. `cd` 없이 `$R`을 쓴다.
- 접속이 안 된다: 공인 IP가 바뀌었을 수 있다. `curl -s https://checkip.amazonaws.com` 결과를 EC2 담당자에게 보낸다. 보안 그룹의 22, 8080, 8081 규칙을 바꿔야 한다.
- 따옴표가 들어간 명령은 메신저 코드 블록으로 주고받는다.

### 계정 정리 (EC2 담당자, perf 전용 기간 종료 시)

```bash
for U in $(getent group perf-runners | cut -d: -f4 | tr , " "); do sudo userdel -r "$U"; done
sudo rm /etc/sudoers.d/perf-runners /etc/sudoers.d/perf-runners-ticketing
sudo groupdel perf-runners
```

보안 그룹에서 팀원 IP의 22, 8080, 8081 규칙을 지운다. perf.env를 열 수 있었으므로 DB 비밀번호를 바꾼다.

## 명령

### `check`: 설정 확인
- `/opt/restless/perf.env`의 이름과 주요 값을 보여 준다. 비밀값은 출력하지 않는다. 프로필, DB 이름, 대기열, 가짜 PG 값을 본다.
- 프로필이 perf가 아니면 멈춘다. DB 이름이 `perf-`로 시작하지 않거나 prod가 들어 있어도 멈춘다. JWT 비밀값이 32바이트보다 짧아도 멈춘다.
- 아무것도 바꾸지 않는다.
- 언제: perf.env를 고친 직후, 테스트 시작 전.

### `start <태그> [--jfr-profile|--no-jfr]`: perf 앱 띄우기
1. `deploy.paused`를 만들어 자동 배포를 멈춘다.
2. 배포 컨테이너 `restless`와 기존 `restless-perf`를 지운다.
3. 태그 이미지를 받아 perf.env로 `restless-perf`를 띄운다. 포트는 8080, 8081이다. JFR 기본값은 `settings=default`다. 진단 회차의 `--jfr-profile`은 `settings=profile`과 `stackdepth=256`을 쓴다. `--no-jfr`를 주면 스크립트가 JFR 옵션을 추가하지 않는다. 켠 회차와 끈 회차, default 회차와 profile 회차의 성능 지표는 직접 비교하지 않는다.
4. health가 응답할 때까지 최대 180초 기다린다.
5. Flyway 결과를 보여 준다. 빈 DB면 이때 스키마가 만들어진다.

- 언제: 시드 전 스키마를 만들 때, 측정 직전.
- perf.env는 컨테이너를 만들 때만 읽힌다. perf.env를 바꿨거나 테스트할 코드가 바뀌어 새 태그가 필요하면 `start`를 다시 한다. 둘 다 그대로면 다시 할 필요가 없다.

### `stop-app`: perf 앱만 정지
- `restless-perf`를 종료 대기 한도 60초로 멈춘다. 자동 배포는 멈춘 채로 둔다. JFR은 다시 시작하거나 정리하기 전에 [파일을 꺼낸다](../../docs/testing/drop-performance-procedure.md#7-4-jfr-켜기와-꺼내기).
- 앱을 꺼야 하는 이유는 다음과 같다.
  - `reset-db`: 앱이 커넥션을 잡고 있으면 DB를 지울 수 없다.
  - `seed`: 앱 스케줄러가 시드 데이터를 건드리면 안 된다.
  - `serve-tokens`: 8080을 앱이 쓰고 있으면 토큰을 내보낼 수 없다.

### `seed <scale>`: 시드와 토큰
1. `perf/seed/scale.yml`의 스케일대로 빈 perf DB에 데이터를 넣는다. 스케일 예시는 sale, capacity다.
2. 회원별 서명 토큰을 만든다. `users.csv`, `staff.csv`, `manifest.json`이고 3일 뒤 만료된다.
3. 바로 `verify`로 시드를 점검한다.
4. 토큰 세 파일을 압축 하나로 묶는다.

- 전제: DB가 비어 있고 스키마가 있어야 한다. 그래서 `reset-db` → `start` → `stop-app`을 먼저 한다.

### `lockstats`: DB 잠금 대기 누적값
- MySQL 전체 행 잠금 통계를 보여 준다. 대기 횟수, 대기 시간 합, 최대 대기 시간, 현재 대기 수가 나온다.
- MySQL이 켜진 뒤로 계속 쌓이는 값이다. 측정 전후 차이만 의미가 있다.
- 언제: k6 직전과 직후에 한 번씩.

### `dbconns`: DB 연결 수
- 읽기만 한다. 세 가지를 보여 준다.
  - `max_connections`: MySQL이 받는 최대 연결 수
  - `Threads_connected`, `Max_used_connections`(와 그 시각), `Connection_errors_max_connections`: 지금 연결 수, MySQL이 켜진 뒤 최대 연결 수, 상한 때문에 거절된 연결 수
  - 접속한 곳(IP)과 DB 계정별 연결 수. DB 계정에 PROCESS 권한이 없으면 그 계정의 연결만 보인다. 전체 수는 `Threads_connected`로 본다.
- 언제: 앱 서버를 여러 대 띄우기 전. 앱 서버 수 × 연결 풀 크기(perf 기본 20)에 시드·검증 도구와 다른 사람의 연결을 더해도 `max_connections` 아래여야 한다. 측정 뒤 `Connection_errors_max_connections`가 늘었으면 DB 연결 상한에 걸린 것이다.

### `sample <초> [간격 초]`: 서버 안에서 지표 수집
- 서버 안에서 `127.0.0.1:8081/actuator/prometheus`를 간격(기본 1초, 1~60)마다 읽어 CSV 한 줄씩 표준 출력에 쓴다. 정한 시간(1~7200초)이 지나면 끝난다.
- 열은 노트북 수집기 [`sample-actuator.sh`](../scenarios/sample-actuator.sh)와 같다. DB 연결 대기, Tomcat 바쁜 스레드, CPU, 힙, GC, SSE 연결 수 등이고 끝에 `hikaricp_connections_acquire_seconds_max`(DB 연결을 얻기까지 가장 오래 기다린 시간)가 있다.
- 왜: 노트북에서 2초마다 수집하면 요청이 몰리는 몇 초 동안 수집 요청도 밀려 행이 빈다. 서버 안에서 읽으면 그 순간도 남는다. 앱이 응답하지 못한 초는 시각만 있는 빈 행으로 남는다.
- 노트북에 파일로 받는 예 (측정 시간보다 넉넉히):

```bash
ssh fanq-perf 'sudo -u ubuntu /home/ubuntu/restless/perf/ec2/perf-ec2.sh sample 1200' > server-metrics.csv &
```

- `ssh`를 먼저 끊으면 수집도 멈춘다. 앱이 꺼져 있으면 경고를 내고 빈 행을 남긴다.
- 경매 실행기(`auction-run.sh`)는 `PERF_SSH_TARGETS`가 있으면 서버마다 이 명령과 `prom`(측정 전후 전체 지표)을 직접 띄운다.

### `prom`: 전체 지표 한 번
- 서버 안에서 `127.0.0.1:8081/actuator/prometheus` 응답 전체를 표준 출력에 한 번 쓴다. 읽기만 한다.
- 왜: ALB 뒤 서버는 노트북에서 8081에 닿지 않는다. 측정 전후 두 파일의 차이로 샘플 열에 없는 값을 본다.

### 함께 쓰는 명령

| 명령 | 하는 일 |
|---|---|
| `reset-db` | perf DB를 지우고 빈 DB로 다시 만든다. 앱이 꺼져 있어야 하고 DB 이름을 입력해 확인한다 |
| `serve-tokens` | 토큰 압축 파일을 8080으로 한 번만 내보낸다. 받으면 바로 끝나고 5분이 지나면 닫힌다 |
| `verify <scale>` | 불변식, 금액, FK를 검사한다. 부하 뒤 `seed baseline` 검사 실패는 정상이다 |
| `finish` | perf 앱을 지우고 자동 배포를 다시 켠다. 고정 서버용이라 그 서버가 없는 지금은 대상이 없다 |

## 도메인 A → B → C 순서

공통 전제
- 같은 `perf-restless` DB를 쓰면 도메인마다 `reset-db`를 한다.
- 도메인끼리 시간이 겹치면 안 된다. 앱 컨테이너와 DB가 하나라 결과가 섞인다.

### 기간 시작에 한 번 (콘솔)
- CPU 크레딧을 무제한으로 바꾸고 `CPUCreditBalance` 시작값을 적는다.
- 앱 서버와 DB 서버(EC2 MySQL)의 EC2 세부 모니터링을 켠다.

### 각 도메인 차례

```bash
cd ~/restless && git pull -q

# 1. 내 실험 설정
sudo vi /opt/restless/perf.env          # 필요한 값만 변경
perf/ec2/perf-ec2.sh check

# 2. 빈 DB와 스키마
perf/ec2/perf-ec2.sh stop-app           # 앱이 없다는 에러가 나도 괜찮다
perf/ec2/perf-ec2.sh reset-db           # perf-restless 입력
perf/ec2/perf-ec2.sh start sha-<태그> --no-jfr && perf/ec2/perf-ec2.sh stop-app

# 3. 시드와 토큰
perf/ec2/perf-ec2.sh seed <내 도메인 스케일>
perf/ec2/perf-ec2.sh serve-tokens       # 담당자 노트북에서 curl로 받아 해당 팀원에게 개인 메시지로 보낸다
                                        # 팀원: tar -xzf <파일> -C perf/seed/out

# 4. 측정
perf/ec2/perf-ec2.sh start sha-<태그> && perf/ec2/perf-ec2.sh lockstats   # 측정 전 값
#    → 부하 발생기에서 k6 실행. 판정 회차는 같은 서브넷 EC2, 노트북은 진단만
perf/ec2/perf-ec2.sh lockstats                                            # 측정 후 값
perf/ec2/perf-ec2.sh verify <스케일> | awk '$1=="check" && $NF!=0'
#    결제가 있는 시나리오면 reset 전에 결제 확인 쿼리를 돌린다

# 5. 같은 도메인을 한 번 더 재려면 2번부터 반복한다

# 6. 다음 도메인에 넘기기
sudo vi /opt/restless/perf.env          # 내가 바꾼 값 되돌리기. 대기열 true, 추가한 줄 삭제
perf/ec2/perf-ec2.sh check              # 앱은 그대로 둔다. finish 하지 않는다
```

부하 발생기 쪽 토큰 받기

```bash
mkdir -p perf/seed/out && curl -fo perf/seed/out/seed-out.tar.gz http://perf-app:8080/seed-out.tar.gz
tar -xzf perf/seed/out/seed-out.tar.gz -C perf/seed/out && rm perf/seed/out/seed-out.tar.gz
```

### 도메인별로 달라지는 것

| | A (예: 드롭) | B (예: 경매) | C (예: 티켓팅) |
|---|---|---|---|
| perf.env | 대기열, TTL | 각자 필요한 값 | 각자 필요한 값 |
| 스케일 | sale, capacity | base 등 | base 등 |
| 태그 | 각자 고정 | 각자 고정 | 각자 고정 |

### 기간 종료

고정 서버를 쓰던 때의 마지막 단계다. 그 서버는 2026-12-01에 정리했다(#672).

```bash
perf/ec2/perf-ec2.sh finish             # 3분 안에 배포 컨테이너가 다시 뜬다
```

콘솔에서 CPU 크레딧을 표준으로 되돌리고 `CPUCreditBalance` 끝값을 적는다. 모니터링을 끈다.

## 자주 하는 실수

- `perf-ec2.sh: command not found`: `~/restless`에서 `perf/ec2/perf-ec2.sh`로 실행한다. 폴더 안에서는 `./perf-ec2.sh`처럼 `./`를 붙인다.
- 재접속한 EC2 터미널은 `~`에서 시작한다. 먼저 `cd ~/restless`를 한다.
- `serve-tokens` 뒤 앱이 꺼진 채로 k6를 돌리면 연결이 거부된다. 측정 전에 `start`를 한다.
- 측정 전 `lockstats`를 빠뜨리면 차이를 구할 수 없다. `start && lockstats`를 한 줄로 친다.
- 결제 확인 쿼리는 `reset-db` 전에 돌린다. 지우고 나면 확인할 수 없다.
