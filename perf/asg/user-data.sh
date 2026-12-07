#!/bin/bash
# 데모 ASG(fanq-asg) 시작 템플릿 user-data 원본 (#682). build-user-data.sh가 이미지와 워밍업 파일 자리를 채운다. 이 파일을 직접 시작 템플릿에 넣지 않는다.
# 수명 주기 훅(fanq-asg-launch-hook) 대기 안에서 앱 컨테이너를 띄우고, health UP 뒤 워밍업(perf/warmup)을 돌리고, CompleteLifecycleAction(CONTINUE)을 부른다.
# 앱 시작 전 단계(env, DB, 컨테이너)가 실패하면 ABANDON으로 끝내 트래픽을 받지 않게 한다.
# 워밍업이 실패하거나 시간이 모자라면 기록만 하고 CONTINUE한다. 워밍업 없이라도 붙는 편이 서버가 없는 것보다 낫다.
# 필요 권한: 인스턴스 역할에 autoscaling:CompleteLifecycleAction (fanq-asg). 비밀값은 이 파일에 넣지 않는다.
# 시각 기록: /var/log/asg-boot.log (epoch ms와 단계). 리드 타임 계산에 쓴다.
set -uo pipefail
LOG=/var/log/asg-boot.log
mark() { echo "$(date +%s%3N) $*" >> $LOG; }
mark userdata-start
START=$(date +%s)
ASG=fanq-asg; HOOK=fanq-asg-launch-hook; REGION=ap-northeast-2
TOK=$(curl -fsS -X PUT http://169.254.169.254/latest/api/token -H 'X-aws-ec2-metadata-token-ttl-seconds: 300')
IID=$(curl -fsS -H "X-aws-ec2-metadata-token: $TOK" http://169.254.169.254/latest/meta-data/instance-id)
finish() { # finish CONTINUE|ABANDON <reason>
  mark "lifecycle-$1 $2"
  python3 - "$1" "$IID" "$ASG" "$HOOK" "$REGION" >> $LOG 2>&1 <<'PY2'
import sys, boto3
r, iid, asg, hook, region = sys.argv[1:]
try:
    boto3.client("autoscaling", region_name=region).complete_lifecycle_action(
        AutoScalingGroupName=asg, LifecycleHookName=hook, InstanceId=iid, LifecycleActionResult=r)
    print("complete_lifecycle_action", r, "ok")
except Exception as e:  # 훅 없이 뜬 인스턴스면 실패한다. 기록만 한다
    print("complete_lifecycle_action", r, "failed:", e)
PY2
  [[ $1 == CONTINUE ]] && exit 0 || exit 1
}

U=/home/ubuntu
W=$U/.ai-output/perf/bucket16-h
IMAGE=__IMAGE__
C=restless-perf-bucket16-h
install -d -o ubuntu -g ubuntu -m 700 $W
ENV=$W/measurement.env

# DB 주소는 DB VIP(10.0.8.50)로 바꾼다. 앱이 떠 있는 날 복제본 전환 때 VIP만 옮기면 된다(perf/db-switchover, #696).
# 앱 설정: 통합 부하 측정과 같다(동시 처리 상한 켬, 풀 20, 상태 조회 상한 8, JIT는 이미지 기본값, 대기열 스케줄러 켬, 가짜 PG).
( umask 077
  awk '
    /^DB_URL=jdbc:mysql:/ { sub(/\/\/10\.0\.8\.231:/, "//10.0.8.50:"); sub(/\/perf-restless[?]/, "/perf-bucket16-h?"); sub(/\/perf-restless$/, "/perf-bucket16-h?useLocalSessionState=true\\&useServerPrepStmts=true\\&cachePrepStmts=true\\&prepStmtCacheSize=250\\&prepStmtCacheSqlLimit=2048") }
    !/^(SERVER_TOMCAT_MAXCONNECTIONS|SERVER_TOMCAT_ACCEPTCOUNT|AUCTION_STREAM_MAX_CONNECTIONS|JAVA_TOOL_OPTIONS|RESTLESS_CONCURRENCY_ENABLED|RESTLESS_DROP_QUEUE_ADMIT_RATE_PER_SECOND|RESTLESS_DROP_QUEUE_CONCURRENCY_ENTRY_MAX|RESTLESS_DROP_QUEUE_CONCURRENCY_STATUS_MAX|SPRING_APPLICATION_JSON|SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE|PG_PROVIDER|PG_FAKE_APPROVE_DELAY|PG_FAKE_REJECT_RATE|PG_FAKE_UNKNOWN_RATE|PG_FAKE_LOST_RESPONSE_RATE|RESTLESS_DROP_QUEUE_REQUIRED|RESTLESS_DROP_QUEUE_SCHEDULER_ENABLED|RESTLESS_DROP_QUEUE_ADMIT_PER_RUN|RESTLESS_DROP_QUEUE_SCHEDULER_FIXED_DELAY_MS)=/ { print }
  ' /opt/restless/perf.env > $ENV
  printf '%s\n' 'PG_PROVIDER=fake' 'PG_FAKE_APPROVE_DELAY=300ms' 'PG_FAKE_REJECT_RATE=0' 'PG_FAKE_UNKNOWN_RATE=0' 'PG_FAKE_LOST_RESPONSE_RATE=0' \
    'RESTLESS_DROP_QUEUE_REQUIRED=true' 'RESTLESS_DROP_QUEUE_SCHEDULER_ENABLED=true' 'RESTLESS_DROP_QUEUE_ADMIT_PER_RUN=100' 'RESTLESS_DROP_QUEUE_SCHEDULER_FIXED_DELAY_MS=1000' \
    'SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=20' 'RESTLESS_DROP_QUEUE_CONCURRENCY_ENTRY_MAX=4' 'SERVER_TOMCAT_ACCEPTCOUNT=1000' 'SERVER_TOMCAT_MAXCONNECTIONS=15000' \
    'AUCTION_STREAM_MAX_CONNECTIONS=6000' 'RESTLESS_DROP_QUEUE_CONCURRENCY_STATUS_MAX=8' \
    'SPRING_APPLICATION_JSON={"management.metrics.distribution.percentiles-histogram.hikaricp.connections.acquire":true,"management.metrics.distribution.percentiles-histogram.hikaricp.connections.usage":true}' \
    'RESTLESS_CONCURRENCY_ENABLED=true' >> $ENV )
chown ubuntu:ubuntu $ENV
grep -q '^DB_URL=jdbc:mysql://[^/]*/perf-bucket16-h?' $ENV || finish ABANDON env-bad-db-url
# DB 연결 시간 제한(#760). 복제본 전환 때 VIP 이동 직후 패킷이 버려진 연결을 드라이버가 끝없이 기다려 풀이 0개가 됐다.
# socketTimeout은 관측된 가장 긴 잠금 대기(1.85초)보다 넉넉하다. Flyway는 긴 마이그레이션 문장이 끊기지 않게
# 시간 제한 없는 원래 URL로 따로 접속한다. URL을 주면 Flyway는 앱 풀의 계정을 물려받지 않으므로 계정도 함께 준다.
fw=$(sed -n 's/^DB_URL=/SPRING_FLYWAY_URL=/p; s/^DB_USERNAME=/SPRING_FLYWAY_USER=/p; s/^DB_PASSWORD=/SPRING_FLYWAY_PASSWORD=/p' $ENV)
printf '%s\n' "$fw" >> $ENV; unset fw
sed -i -E '/^DB_URL=/{ /[?&]$/! s/$/\&/; s/$/connectTimeout=3000\&socketTimeout=10000/ }' $ENV
grep -q '^DB_URL=.*[?&]connectTimeout=3000&socketTimeout=10000$' $ENV && [[ $(grep -c '^SPRING_FLYWAY_' $ENV) == 3 ]] || finish ABANDON env-no-db-timeout
mark env-ready

# DB가 켜지고 스키마가 읽힐 때까지 기다린다. 아침에 DB와 ASG를 함께 켜면 DB가 늦을 수 있다. 최대 20분
dbcheck() {
  local url host user pass
  url=$(grep '^DB_URL=' $ENV); [[ $url =~ //([^:/]+) ]] && host=${BASH_REMATCH[1]}
  user=$(sed -n 's/^DB_USERNAME=//p' $ENV); pass=$(sed -n 's/^DB_PASSWORD=//p' $ENV)
  MYSQL_PWD="$pass" mysql -h "$host" -u "$user" -N -e 'SELECT COUNT(*) FROM `perf-bucket16-h`.flyway_schema_history' 2>/dev/null | grep -qv '^0$'
}
for i in $(seq 1 240); do dbcheck && break; sleep 5; done  # 훅 하트비트 1800초 안에 끝나도록 20분
dbcheck || finish ABANDON db-timeout
mark db-ready

# 훅 HeartbeatTimeout 1800초(DefaultResult ABANDON) 안에 끝나야 한다. 워밍업은 최대 약 480초(이미지 받기, 대상, 150초, 대기 150초, 여유)라
# user-data 시작부터 1250초가 지났으면 건너뛴다. 워밍업 전체는 600초에서 끊는다.
WRC=none
warmup() {
  local elapsed=$(( $(date +%s) - START ))
  (( elapsed < 1250 )) || { mark "warmup-skip budget elapsed=$elapsed"; WRC=skip; return; }
  local wd=/opt/restless/warmup
  rm -rf $wd; install -d -m 700 $wd
__WARMUP_FILES__
  INSTANCE_ID=$IID timeout 600 bash $wd/warmup.sh $ENV $wd; WRC=$?
}

docker image inspect $IMAGE >/dev/null 2>&1 || { mark image-pull-start; sudo -u ubuntu docker pull -q $IMAGE >/dev/null; mark image-pull-done; }
docker rm -f $C >/dev/null 2>&1
docker run -d --name $C --env-file $ENV --network host $IMAGE >/dev/null || finish ABANDON container-start-failed
mark container-started
for i in $(seq 1 120); do
  curl -qfsS --max-time 2 http://127.0.0.1:8081/actuator/health 2>/dev/null | grep -q '"status":"UP"' && { mark app-healthy; warmup; finish CONTINUE "warmup-$WRC"; }
  [[ "$(docker inspect -f '{{.State.Running}}' $C)" == true ]] || break
  sleep 2
done
mark app-unhealthy
docker logs --tail 40 $C >> $LOG 2>&1
finish ABANDON app-unhealthy
