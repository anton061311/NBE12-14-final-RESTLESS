#!/usr/bin/env bash
# DB 복제본 전환 공통 값과 함수 (#696). replica.sh, switch.sh, vip.sh가 source한다.
# 비밀값: 복제 계정 비밀번호는 ~/.fanq-repl(600)에만 둔다. MySQL root 비밀번호는 각 DB 서버 컨테이너 환경에서 읽는다.
export AWS_PAGER="" AWS_REGION=${AWS_REGION:-ap-northeast-2} AWS_PROFILE=${AWS_PROFILE:-default}
PRIMARY_ID=${PRIMARY_ID:-i-012c4cd085e93faf1}      # fanq-db-ec2 (용량 Lambda가 관리하는 DB)
SUBNET=${SUBNET:-subnet-0a6233b082c6ff5e2}          # 10.0.0.0/20, 2a. VIP는 같은 서브넷 안에서만 옮길 수 있다
DB_SG=${DB_SG:-sg-0dc01858c0183395e}
VIP=${VIP:-10.0.8.50}; DEV=${DEV:-ens5}
# VIP는 두 DB OS에 /32로 늘 붙여 둔다(#728). 트래픽은 AWS ENI 할당이 정한다. /20이면 할당받지 않은 쪽 OS가
# VIP를 나가는 연결의 출발 주소로 고를 수 있고 AWS가 그 패킷을 버린다. 접두어 길이는 os_vip_ensure에 /32로 고정한다

KEY=${KEY:-$HOME/.ssh/fanq-keypair.pem}; KEY_NAME=${KEY_NAME:-fanq-keypair}
REPL_USER=${REPL_USER:-repl}; REPL_PASS_FILE=${REPL_PASS_FILE:-$HOME/.fanq-repl}
LOG=${LOG:-/dev/null}

ms() { python3 -c 'import time;print(int(time.time()*1000))'; }
log() { local m; m="$(ms) $*"; echo "[$(date +%T)] $*"; echo "$m" >> "$LOG"; }
die() { log "ERROR $*"; exit 1; }
pub_of() { aws ec2 describe-instances --instance-ids $1 --query 'Reservations[0].Instances[0].PublicIpAddress' --output text; }
priv_of() { aws ec2 describe-instances --instance-ids $1 --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text; }
eni_of() { aws ec2 describe-instances --instance-ids $1 --query 'Reservations[0].Instances[0].NetworkInterfaces[0].NetworkInterfaceId' --output text; }
vip_owner_eni() { aws ec2 describe-network-interfaces --filters Name=addresses.private-ip-address,Values=$VIP --query 'NetworkInterfaces[0].NetworkInterfaceId' --output text; }
# hssh <instance-id> <command>: 공인 IP로 ubuntu 접속. 연결은 ControlMaster로 재사용해 전환 중 지연을 줄인다
hssh() { local id=$1; shift; local ip; ip=$(cached_pub $id)
  command ssh -i "$KEY" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=8 -o ControlMaster=auto -o ControlPath=$HOME/.ssh/cm-dbsw-%h -o ControlPersist=30m ubuntu@$ip "$@"; }
# 맥 기본 bash 3.2라 연관 배열이 없다. prime_pub로 본 셸 변수에 공인 IP를 담아 두면 전환 중 AWS 조회가 없다
prime_pub() { local v=PUB_${1//-/_}; printf -v $v '%s' "$(pub_of $1)"; }
cached_pub() { local v=PUB_${1//-/_}; if [[ -n ${!v:-} ]]; then echo "${!v}"; else pub_of $1; fi; }
# rsql <instance-id> <sql>: 그 서버 MySQL에 root로 실행(-N, 탭 구분). 비밀번호는 서버 안에서만 읽는다
rsql() { local id=$1; shift
  printf '%s\n' "$*" | hssh $id 'P=$(sudo docker inspect perf-mysql --format "{{range .Config.Env}}{{println .}}{{end}}" | sed -n "s/^MYSQL_ROOT_PASSWORD=//p"); sudo docker exec -i -e MYSQL_PWD="$P" perf-mysql mysql -uroot -N --batch'; }
# os_vip_ok <instance-id>: OS에 VIP가 /32로만 있다. /20이 함께 남아 있으면 /32를 쓰는 이유(출발 주소)가 깨지므로 거부한다
os_vip_ok() { hssh $1 "ip -br addr show $DEV | grep -q ' $VIP/32' && ! ip -br addr show $DEV | grep -q ' $VIP/20'"; }
# os_vip_ensure <instance-id>: OS에 VIP/32만 있게 한다. 예전 /20은 /32가 이미 있어도 지운다(netplan으로 재부팅 뒤에도 유지)
os_vip_ensure() { hssh $1 "sudo ip addr del $VIP/20 dev $DEV 2>/dev/null; ip -br addr show $DEV | grep -q ' $VIP/32' || sudo ip addr add $VIP/32 dev $DEV; printf 'network:\n  version: 2\n  ethernets:\n    $DEV:\n      addresses: [$VIP/32]\n' | sudo tee /etc/netplan/60-fanq-vip.yaml >/dev/null && sudo chmod 600 /etc/netplan/60-fanq-vip.yaml" && os_vip_ok $1; }
repl_pass() { [[ -s $REPL_PASS_FILE ]] || die "no $REPL_PASS_FILE"; cat "$REPL_PASS_FILE"; }
# point_replica <replica-id> <source-private-ip>: GTID 자동 위치로 복제 시작. 비밀번호는 stdin으로만 넘긴다
point_replica() { local id=$1 src=$2
  rsql $id "STOP REPLICA; RESET REPLICA ALL; CHANGE REPLICATION SOURCE TO SOURCE_HOST='$src', SOURCE_PORT=3306, SOURCE_USER='$REPL_USER', SOURCE_PASSWORD='$(repl_pass)', SOURCE_AUTO_POSITION=1, SOURCE_SSL=1, SOURCE_CONNECT_RETRY=5, SOURCE_RETRY_COUNT=8640; START REPLICA;"; }
replica_status() { rsql $1 "SELECT SERVICE_STATE FROM performance_schema.replication_connection_status UNION ALL SELECT SERVICE_STATE FROM performance_schema.replication_applier_status;" | paste -sd' ' -; }
