#!/bin/bash
# 새 앱 서버 워밍업 (#675). ASG user-data가 앱 UP 뒤, CompleteLifecycleAction(CONTINUE) 전에 root로 부른다.
#   warmup.sh <measurement.env> <workdir>
# 순서: 워밍업 대상 만들기(SQL) -> 공개 조회 API로 대상 확인 -> k6 컨테이너로 150초 -> 대상 숨기기(SQL) -> 컴파일러 스레드 CPU -> 150초 대기 -> CPU 다시.
# 어느 단계든 실패하면 기록만 남기고 0이 아닌 값으로 끝난다. 부르는 쪽은 결과와 관계없이 CONTINUE한다.
# 비밀값(DB 비밀번호, JWT 비밀값)은 화면, 로그, 명령줄 인자에 남기지 않는다. 환경 변수로만 넘긴다.
set -uo pipefail
ENVF=$1; W=$2
LOG=${WARMUP_BOOT_LOG:-/var/log/asg-boot.log}; OUT=/var/log/asg-warmup; mkdir -p $OUT
mark() { echo "$(date +%s%3N) $*" >> $LOG; }
K6_IMAGE=${K6_IMAGE:-grafana/k6:2.4.0}
APP=${APP_CONTAINER:-restless-perf-bucket16-h}
WARM=${WARMUP_SECONDS:-150}; GAP=${WARMUP_GAP_SECONDS:-150}
val() { sed -n "s/^$1=//p" $ENVF | tail -1; }

# 컴파일러 스레드 누적 CPU 틱(1틱 10ms). .ai-output/perf/2026-11-29-integrated/scripts/threadcpu.sh와 같은 방식
threadcpu() { # threadcpu <label>
  local pid; pid=$(docker inspect -f '{{.State.Pid}}' $APP 2>/dev/null)
  [[ -n $pid && $pid != 0 ]] || { echo "$(date +%s) $1 nojvm 0" >> $OUT/threadcpu.tsv; return; }
  for t in /proc/$pid/task/*; do
    c=$(cat $t/comm 2>/dev/null) || continue
    s=$(sed 's/.*) //' $t/stat 2>/dev/null | awk '{print $12+$13}') || continue
    case "$c" in "C2 CompilerThre"*) k=C2 ;; "C1 CompilerThre"*) k=C1 ;; "GC Thread"*|G1*) k=GC ;; *) k=other ;; esac
    echo "$k $s"
  done | awk -v t=$(date +%s) -v l=$1 '{a[$1]+=$2} END{for(k in a) print t, l, k, a[k]}' >> $OUT/threadcpu.tsv
}

# DB 접속 정보. user-data와 같은 방식으로 measurement.env에서 읽는다
url=$(val DB_URL); [[ $url =~ //([^:/]+)(:([0-9]+))?/([^?]+) ]] || { mark warmup-skip bad-db-url; exit 2; }
DBH=${BASH_REMATCH[1]}; DBP=${BASH_REMATCH[3]:-3306}; DBN=${BASH_REMATCH[4]}
export MYSQL_PWD; MYSQL_PWD=$(val DB_PASSWORD)
sql() { mysql -h "$DBH" -P "$DBP" -u "$(val DB_USERNAME)" --batch -N "$DBN" "$@"; }
export JWT_SECRET; JWT_SECRET=$(val JWT_SECRET); [[ ${#JWT_SECRET} -ge 32 ]] || { mark warmup-skip no-jwt-secret; exit 2; }
# 실제 PG를 부르지 않는다. 가짜 PG일 때만 결제 단계(티켓팅)를 돌린다
[[ $(val PG_PROVIDER) == fake ]] && PAY=1 || PAY=0

# 1. k6 이미지. 받는 시간을 따로 남긴다(준비 시간 계산용)
if [[ -z ${K6_BIN:-} ]] && ! docker image inspect $K6_IMAGE >/dev/null 2>&1; then
  mark k6-pull-start; docker pull -q $K6_IMAGE >/dev/null 2>&1 || { mark warmup-skip k6-pull-failed; exit 3; }; mark k6-pull-done
fi

# 2. 워밍업 대상 만들기. 서버마다 instance id를 붙인 새 대상이다
TAG=${INSTANCE_ID:-$(hostname)}
mark warmup-targets-start
# 재고 버킷 수는 앱 설정(restless.drop.inventory.bucket-count, 기본 4)과 맞춘다. env에 없으면 SQL 기본값 4를 쓴다
K=$(val RESTLESS_DROP_INVENTORY_BUCKETCOUNT); [[ $K =~ ^[0-9]+$ ]] && KSET="SET @bucket_count = $K;" || KSET=
row=$( { printf "SET @tag = '%s';\n%s\n" "$TAG" "$KSET"; cat $W/create-targets.sql; } | sql 2>>$OUT/sql.err | tail -1)
read -r DROP_ID VARIANT_IDS FM_EVENT_ID PERFORMANCE_ID AUCTION_ID ORGANIZER_ID <<<"$row"
for v in "$DROP_ID" "$FM_EVENT_ID" "$PERFORMANCE_ID" "$AUCTION_ID" "$ORGANIZER_ID"; do [[ $v =~ ^[0-9]+$ ]] || { mark warmup-skip create-failed; tail -5 $OUT/sql.err >> $LOG; exit 4; }; done
[[ $VARIANT_IDS =~ ^[0-9]+(,[0-9]+)*$ ]] || { mark warmup-skip create-failed-variants; exit 4; }
echo "$TAG drop=$DROP_ID variants=$VARIANT_IDS fm=$FM_EVENT_ID performance=$PERFORMANCE_ID auction=$AUCTION_ID" > $OUT/targets.txt
mark "warmup-targets-created $(cat $OUT/targets.txt)"

# 숨기기는 실패하면 5초 뒤 한 번 더 한다. 두 번 돌려도 결과가 같다(hide-targets.sql). 그래도 실패하면 대상이 목록에 남으니 기록한다
hide_once() {
  { printf 'SET @drop_id = %s, @fm_event_id = %s, @performance_id = %s, @auction_id = %s;\n' "$DROP_ID" "$FM_EVENT_ID" "$PERFORMANCE_ID" "$AUCTION_ID"
    cat $W/hide-targets.sql; } | sql >>$OUT/sql.err 2>&1
}
hide() {
  [[ -z ${HIDDEN:-} ]] || return 0
  hide_once && { HIDDEN=1; mark warmup-targets-hidden; return; }
  mark warmup-hide-retry; sleep 5
  hide_once && { HIDDEN=1; mark warmup-targets-hidden; } || mark "warmup-hide-failed $(cat $OUT/targets.txt)"
}
# 대상을 만든 뒤에는 어떻게 끝나든(timeout의 TERM 포함) 숨기기를 거친다
trap 'hide' EXIT
trap 'mark warmup-terminated; exit 124' TERM INT

# 3. 공개 조회 API로 대상이 정상으로 읽히는지 확인한다. 틀리면 워밍업 없이 숨기고 끝낸다
# 확인용 토큰: 워밍업 계정 90001, 5분. warmup.js와 같은 서명(HS256, sub, role, iat, exp)
CHECK_TOKEN=$(python3 -c 'import base64,hmac,hashlib,json,os,time
b=lambda x: base64.urlsafe_b64encode(x).rstrip(b"=").decode()
n=int(time.time()); h=b(json.dumps({"alg":"HS256"},separators=(",",":")).encode())
p=b(json.dumps({"sub":"90001","role":"USER","iat":n,"exp":n+300},separators=(",",":")).encode())
print(h+"."+p+"."+b(hmac.new(os.environ["JWT_SECRET"].encode(),(h+"."+p).encode(),hashlib.sha256).digest()))')
check() { # check <name> <url> <python 조건식, 변수 d> <auth 0|1>
  local body auth=(); [[ $4 == 1 ]] && auth=(-H "Authorization: Bearer $CHECK_TOKEN")
  body=$(curl -qfsS --max-time 5 "${auth[@]}" "http://127.0.0.1:8080$2") || { mark "warmup-check-failed $1 http"; return 1; }
  python3 -c "import json,sys; d=json.loads(sys.stdin.read()); sys.exit(0 if ($3) else 1)" <<<"$body" || { mark "warmup-check-failed $1 $(head -c 200 <<<"$body")"; return 1; }
}
source $W/checks.sh   # CHECKS 배열: "이름|경로|조건식". create-targets.sql과 같이 고친다
for c in "${CHECKS[@]}"; do IFS='|' read -r n p e a <<<"$c"
  check "$n" "$p" "$e" "$a" || { hide; exit 5; }
done
mark warmup-checked

# 4. 워밍업. 대상은 localhost:8080(--network host). 시간을 넘기면 끊는다
mark warmup-start
export DROP_ID VARIANT_IDS FM_EVENT_ID PERFORMANCE_ID AUCTION_ID ORGANIZER_ID PAY DURATION=${WARM}s
if [[ -n ${K6_BIN:-} ]]; then  # 로컬 확인용: 컨테이너 대신 k6 바이너리
  SUMMARY_PATH=$OUT/warmup-summary.json timeout $((WARM + 60)) $K6_BIN run -q --no-color $W/warmup.js > $OUT/k6.log 2>&1
else
  timeout $((WARM + 60)) docker run --rm --name restless-warmup --network host -u 0 -v $W:/warmup:ro -v $OUT:/out \
    -e JWT_SECRET -e DROP_ID -e VARIANT_IDS -e FM_EVENT_ID -e PERFORMANCE_ID -e AUCTION_ID -e ORGANIZER_ID -e PAY -e DURATION \
    -e SUMMARY_PATH=/out/warmup-summary.json $K6_IMAGE run -q --no-color /warmup/warmup.js > $OUT/k6.log 2>&1
fi
rc=$?
[[ -n ${K6_BIN:-} ]] || docker rm -f restless-warmup >/dev/null 2>&1
mark "warmup-done rc=$rc"
# 컴파일러 CPU는 10초 간격 두 표본의 차이로 본다(틱 차이 / 1000 = 코어 몫)
threadcpu warm-end-a
hide
sleep 10; threadcpu warm-end-b

# 5. 컴파일이 잦아들기를 기다린다
sleep $((GAP - 20)); threadcpu gap-end-a
sleep 10; threadcpu gap-end-b
mark warmup-gap-done
exit $rc
