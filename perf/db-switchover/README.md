# DB 복제본 전환

앱이 떠 있는 날 DB 타입을 바꿀 때 쓰는 스크립트다(#696, [ADR-0012](../../docs/decisions/0012-event-time-scaling.md)). 정지, 타입 변경, 시작 방식은 앱이 약 80초 멈춘다. 이 방식은 쓰기를 약 3초 멈춘다(2026-12-01 시험, VIP 이동 병렬화 전).
평소처럼 앱과 DB가 꺼진 날은 용량 Lambda가 꺼진 DB에서 타입을 바꾸므로 이 스크립트가 필요 없다.

| 파일 | 하는 일 |
|---|---|
| `vip.sh prepare` | 주 DB ENI에 보조 사설 IP(DB VIP, 10.0.8.50)를 붙이고 OS에 추가한다(netplan으로 재부팅 뒤에도 유지). DB SG 자기 참조 3306과 복제 계정을 만든다 |
| `replica.sh create [유형]` | 주 DB의 AMI를 재부팅 없이 만들고 복제본을 띄운다. 팀 SCP가 t3.xlarge 바로 띄우기를 막아 small로 띄운 뒤 바꾼다. 데이터 파일을 미리 읽고 GTID 자동 위치로 복제를 시작한다 |
| `switch.sh <SRC> <DST> [--dry-run]` | 쓰기를 SRC에서 DST로 넘긴다 |
| `replica.sh delete <ID>` | 복제본, AMI, 스냅샷을 지운다. VIP를 가진 인스턴스는 지우지 않는다 |

## 전제

- 주 DB MySQL에 바이너리 로그와 GTID가 켜져 있다(`server_id`, `log_bin`, `sync_binlog = 1`, `binlog_format = ROW`, `gtid_mode = ON`, `enforce_gtid_consistency = ON`). 켜는 데 재시작 한 번이 든다. 통합 부하에서 판정을 바꾸지 않았다(#696 관문).
- 앱의 `DB_URL`이 VIP를 가리킨다. 주 DB의 원래 사설 IP를 가리키는 앱은 전환 뒤 읽기 전용 DB에 붙어 쓰기가 실패한다.
- 복제 계정 비밀번호는 `~/.fanq-repl`에만 둔다. 저장소에 넣지 않는다.
- 맥 기본 bash 3.2에서 돈다. 노트북 IP가 DB SG 22번에 열려 있어야 한다.

## 행사 전후 절차 (앱이 떠 있는 날)

1. SSM `/fanq/asg/schedule`을 백업하고 `"dbKeepRunning": true`와 작업 구간 freeze를 넣는다. 용량 Lambda가 DB를 멈추거나 대수를 바꾸지 않게 하려는 것이다.
2. `replica.sh create t3.xlarge`. 약 12분 걸린다(AMI 7분 34초, 타입 변경, 미리 읽기 92초). 끝에 주 DB와 복제본의 `@@gtid_executed`가 같은지 본다.
3. `switch.sh <주 DB> <복제본> --dry-run`으로 사전 확인만 한다. 그다음 같은 명령을 `--dry-run` 없이 돌린다.
4. 행사가 끝나면 `switch.sh <복제본> <주 DB>`로 되돌린다. 끝 상태는 반드시 원래 인스턴스(`i-012c4cd085e93faf1`)가 주 DB여야 한다. 용량 Lambda가 그 ID로 DB를 켜고 끈다.
5. `replica.sh delete <복제본>`, SSM을 백업값으로 되돌리고 비교한다.

## 전환 순서와 실패 처리

1. 사전 확인: VIP가 SRC에 있음, DST 복제가 돌고 오류 없음, SRC 쓰기 가능, DST super_read_only.
2. SRC `super_read_only`. 이 순간부터 앱 쓰기는 오류를 받는다.
3. VIP 이동을 백그라운드로 시작한다. AWS 재할당, SRC OS에서 빼기, DST OS에 붙이기를 동시에 한다(#718). DST는 아직 읽기 전용이라 VIP가 먼저 옮겨져도 쓰기를 받지 않는다.
4. 그동안 남은 앱 연결을 끊고, DST가 SRC의 GTID 집합까지 따라왔는지 최대 10초 기다리고, DST 복제를 멈춘다.
5. VIP 이동이 끝났는지 확인하고 DST 쓰기를 연다. GTID 같음, 복제 중지, VIP 이동이 모두 성공해야 연다.
6. SRC를 DST의 복제본으로 돌린다. 되돌리기에 쓴다.

중단 경로별 끝 상태(로컬 가짜 시험으로 확인, `.ai-output/perf/2026-12-01-switch-vip-parallel/stubtest-718/`):

| 실패한 곳 | 스크립트가 하는 일 | VIP | SRC | DST | 종료 코드 |
|---|---|---|---|---|---|
| SRC 읽기 전용 설정 | SRC 쓰기 다시 열기 | SRC | 쓰기 | 읽기 전용, 복제 중 | 2 |
| GTID 빈 값, GTID 확인, 복제 중지 | VIP 이동을 기다린 뒤 SRC로 되돌리고 SRC 쓰기를 다시 열고 DST 복제를 다시 붙임 | SRC | 쓰기 | 읽기 전용, 복제 중 | 2 |
| AWS 재할당 또는 DST OS에 VIP 추가 | 위와 같음 | SRC | 쓰기 | 읽기 전용, 복제 중 | 2 |
| 위 실패 뒤 VIP 되돌리기 | 멈춤 | DST ENI 또는 모름 | 읽기 전용 | 읽기 전용 | 1 |
| DST 쓰기 열기 | 멈춤 | DST | 읽기 전용 | 읽기 전용, 복제 멈춤 | 1 |
| SRC를 DST 복제본으로 | 경고만 남김 | DST | 읽기 전용 | 쓰기 | 0 |

- 어느 경로에서도 두 DB가 함께 쓰기 가능한 상태로 끝나지 않는다. SRC를 다시 여는 경로는 VIP가 SRC ENI에 있는 것을 확인한 뒤에만 연다.
- 종료 코드 1은 쓰기가 모두 닫힌 채 멈춘 것이다. 사람이 VIP 위치와 두 DB의 `@@gtid_executed`를 보고 한쪽만 연다. GTID가 같으면 DST를 열고, 다르면 VIP를 SRC로 되돌려 SRC를 연다.
- 중단 경로는 VIP를 되돌리는 만큼(약 1초) 쓰기가 더 오래 닫힌다.

## 주의

- 전환 중 쓰기 실패는 앱이 오류로 돌려준다. 재시도하지 않는 클라이언트는 그 요청을 잃는다(커밋된 쓰기는 잃지 않는다).
- 이 방식은 예고된 타입 교체만 다룬다. 예고 없는 DB 장애에서 자동으로 넘어가지 않는다.
- 전환 시험 실행기는 `.ai-output/perf/2026-12-01-db-switchover/`에 결과와 함께 둔다.
