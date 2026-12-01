#!/usr/bin/env bash
# DB 복제본 만들기와 지우기 (#696).
#   LOG=<경로> bash replica.sh create [유형=t3.xlarge]   주 DB AMI(재부팅 없음) -> 같은 서브넷에 복제본 -> GTID 자동 위치 복제
#   LOG=<경로> bash replica.sh delete <인스턴스 ID>      복제본 종료, AMI 등록 해제, 스냅샷 삭제
# 전제: 주 DB에 바이너리 로그와 GTID가 켜져 있고 복제 계정이 있다(vip.sh prepare).
# 복제본은 처음 부팅할 때 docker보다 먼저(cloud-init bootcmd) auto.cnf를 지워 server_uuid를 새로 받고,
# server_id 2, super_read_only, skip_replica_start로 뜬다. 주 DB와 같은 UUID로 쓰기가 생기는 순간이 없게 하려는 것이다.
set -uo pipefail
cd "$(dirname "$0")" || exit 1; source ./dbsw-lib.sh
prime_pub $PRIMARY_ID
case ${1:-} in
create)
  TYPE=${2:-t3.xlarge}; TAG=fanq-db-replica-$(date +%m%d-%H%M)
  PRIMARY_IP=$(priv_of $PRIMARY_ID)
  [[ $(rsql $PRIMARY_ID "SELECT @@log_bin, @@gtid_mode") == $'1\tON' ]] || die "primary binlog/GTID not on"
  log "create-image $TAG from $PRIMARY_ID (no reboot)"
  AMI=$(aws ec2 create-image --instance-id $PRIMARY_ID --name $TAG --no-reboot --tag-specifications "ResourceType=image,Tags=[{Key=Name,Value=$TAG}]" "ResourceType=snapshot,Tags=[{Key=Name,Value=$TAG}]" --query ImageId --output text) || die "create-image failed"
  log "ami $AMI requested"
  aws ec2 wait image-available --image-ids $AMI || { sleep 60; aws ec2 wait image-available --image-ids $AMI; } || die "ami not available"
  log "ami $AMI available"
  # 주 DB의 mysqld-auto.cnf(SET PERSIST 저장값)는 perf.cnf보다 우선한다. 전환을 한 주 DB에는 read_only OFF가 저장돼 있어
  # 그대로 두면 복제본이 쓰기 가능으로 뜬다(#721). 첫 부팅 때 docker보다 먼저 두 값을 지워 perf.cnf의 읽기 전용이 쓰이게 한다.
  UD=$(cat <<'EOF'
#cloud-config
bootcmd:
  - |
    if [ ! -f /var/lib/fanq-replica-init ]; then
      rm -f /var/lib/perf-mysql/auto.cnf
      sed -i -e "s/^server_id = 1$/server_id = 2/" /etc/perf-mysql/perf.cnf
      grep -q "^super_read_only" /etc/perf-mysql/perf.cnf || printf "read_only = ON\nsuper_read_only = ON\nskip_replica_start = ON\n" >> /etc/perf-mysql/perf.cnf
      f=/var/lib/perf-mysql/mysqld-auto.cnf
      if [ -f "$f" ]; then python3 - "$f" <<'PY'
    import json, sys
    p = sys.argv[1]; d = json.load(open(p))
    for sec in d.values():
        if isinstance(sec, dict):
            for k in ("read_only", "super_read_only"):
                sec.pop(k, None)
    json.dump(d, open(p, "w"))
    PY
      fi
      printf 'network:\n  version: 2\n  ethernets:\n    ens5:\n      addresses: [10.0.8.50/32]\n' > /etc/netplan/60-fanq-vip.yaml
      chmod 600 /etc/netplan/60-fanq-vip.yaml
      touch /var/lib/fanq-replica-init
    fi
EOF
)
  ID=$(aws ec2 run-instances --image-id $AMI --instance-type t3.small --subnet-id $SUBNET --security-group-ids $DB_SG --key-name $KEY_NAME \
        --associate-public-ip-address --user-data "$UD" --metadata-options HttpTokens=required \
        --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=$TAG},{Key=fanq-ami,Value=$AMI}]" \
        --query 'Instances[0].InstanceId' --output text) || die "run-instances failed"
  log "replica $ID launched (t3.small)"
  aws ec2 wait instance-running --instance-ids $ID
  # 팀 SCP가 t3.xlarge RunInstances를 막는다(12-01 dry-run). 정지, 유형 변경, 시작은 허용된다(c16).
  if [[ $TYPE != t3.small ]]; then
    aws ec2 stop-instances --instance-ids $ID >/dev/null; aws ec2 wait instance-stopped --instance-ids $ID
    aws ec2 modify-instance-attribute --instance-id $ID --instance-type "{\"Value\": \"$TYPE\"}" || die "modify type failed"
    aws ec2 start-instances --instance-ids $ID >/dev/null; aws ec2 wait instance-running --instance-ids $ID
    log "replica $ID now $TYPE"
  fi
  prime_pub $ID
  for _ in $(seq 1 60); do hssh $ID true 2>/dev/null && break; sleep 5; done
  log "replica ssh ok $(cached_pub $ID)"
  for _ in $(seq 1 60); do rsql $ID "SELECT 1" >/dev/null 2>&1 && break; sleep 3; done
  v=$(rsql $ID "SELECT @@server_id, @@server_uuid, @@super_read_only, @@gtid_mode")
  u=$(rsql $PRIMARY_ID "SELECT @@server_uuid")
  log "replica mysql: $v (primary uuid $u)"
  [[ $(echo "$v" | cut -f1) == 2 && $(echo "$v" | cut -f3) == 1 && $(echo "$v" | cut -f2) != "$u" ]] || die "replica identity check failed"
  # 복원 볼륨 첫 읽기가 느리다(지연 로딩). 데이터 파일을 한 번 다 읽어 미리 데운다
  t=$(ms); hssh $ID 'sudo find /var/lib/perf-mysql -type f -name "*.ibd" -o -type f -name "ibdata1" -o -type f -name "undo_*" | sudo xargs cat > /dev/null'; log "prewarm data files $(( $(ms) - t )) ms"
  point_replica $ID $PRIMARY_IP || die "point replica failed"
  for _ in $(seq 1 30); do [[ $(replica_status $ID) == "ON ON" ]] && break; sleep 2; done
  log "replica status $(replica_status $ID)"
  rsql $ID "SELECT RECEIVED_TRANSACTION_SET FROM performance_schema.replication_connection_status" | head -c 300; echo
  echo "$ID $AMI" > ${OUT:-/dev/stdout}
  ;;
delete)
  ID=${2:?id}; [[ $ID != "$PRIMARY_ID" ]] || die "refuse to delete primary"
  [[ $(vip_owner_eni) != $(eni_of $ID) ]] || die "replica holds the VIP; switch back first"
  AMI=$(aws ec2 describe-instances --instance-ids $ID --query "Reservations[0].Instances[0].Tags[?Key=='fanq-ami'].Value|[0]" --output text)
  SNAPS=$(aws ec2 describe-images --image-ids $AMI --query 'Images[0].BlockDeviceMappings[].Ebs.SnapshotId' --output text)
  aws ec2 terminate-instances --instance-ids $ID >/dev/null && log "terminate $ID"
  aws ec2 deregister-image --image-id $AMI && log "deregister $AMI"
  for s in $SNAPS; do aws ec2 delete-snapshot --snapshot-id $s && log "delete $s"; done
  aws ec2 wait instance-terminated --instance-ids $ID && log "terminated $ID"
  ;;
*) echo "usage: replica.sh create [type] | delete <id>" >&2; exit 64 ;;
esac
