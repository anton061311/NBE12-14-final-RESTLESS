#!/usr/bin/env bash
# DB VIP 사전 준비와 원복 (#696).
#   LOG=<경로> bash vip.sh prepare   주 DB ENI에 보조 사설 IP(VIP) 붙이기, OS에 IP 추가(netplan으로 재부팅 뒤에도 유지),
#                                    DB SG 자기 참조 3306(복제), 복제 계정 만들기. 바이너리 로그와 GTID가 켜져 있어야 한다.
#   LOG=<경로> bash vip.sh status
#   LOG=<경로> bash vip.sh remove    VIP를 떼고 OS에서 지운다(앱이 VIP를 쓰지 않을 때만).
set -uo pipefail
cd "$(dirname "$0")"; source ./dbsw-lib.sh
P=$PRIMARY_ID; ENI=$(eni_of $P)
case ${1:-} in
prepare)
  [[ $(rsql $P "SELECT @@log_bin, @@gtid_mode") == $'1\tON' ]] || log "WARN binlog/GTID not on yet; replica.sh needs them"
  owner=$(vip_owner_eni)
  if [[ $owner == None || -z $owner ]]; then aws ec2 assign-private-ip-addresses --network-interface-id $ENI --private-ip-addresses $VIP >/dev/null || die "assign failed"; log "assigned $VIP to $ENI"
  else [[ $owner == $ENI ]] || die "VIP already on $owner"; fi
  hssh $P "ip -br addr show $DEV | grep -q ' $VIP/' || sudo ip addr add $VIP/$VIP_CIDR dev $DEV; printf 'network:\n  version: 2\n  ethernets:\n    $DEV:\n      addresses: [$VIP/$VIP_CIDR]\n' | sudo tee /etc/netplan/60-fanq-vip.yaml >/dev/null; sudo chmod 600 /etc/netplan/60-fanq-vip.yaml; sudo netplan generate && ip -br addr show $DEV"
  aws ec2 authorize-security-group-ingress --group-id $DB_SG --ip-permissions "IpProtocol=tcp,FromPort=3306,ToPort=3306,UserIdGroupPairs=[{GroupId=$DB_SG,Description=db-replication}]" >/dev/null 2>&1 && log "sg self 3306 added" || log "sg self 3306 exists or failed"
  [[ -s $REPL_PASS_FILE ]] || { umask 077; python3 -c 'import secrets;print(secrets.token_urlsafe(24))' > $REPL_PASS_FILE; }
  rsql $P "CREATE USER IF NOT EXISTS '$REPL_USER'@'10.0.%' IDENTIFIED BY '$(repl_pass)'; GRANT REPLICATION SLAVE ON *.* TO '$REPL_USER'@'10.0.%';" && log "repl user ready"
  ;;
status)
  echo "vip owner eni: $(vip_owner_eni) (primary eni $ENI)"
  hssh $P "ip -br addr show $DEV"
  rsql $P "SELECT @@hostname, @@server_id, @@read_only, @@super_read_only, @@log_bin, @@gtid_mode, @@gtid_executed"
  ;;
remove)
  hssh $P "sudo ip addr del $VIP/$VIP_CIDR dev $DEV; sudo rm -f /etc/netplan/60-fanq-vip.yaml"
  aws ec2 unassign-private-ip-addresses --network-interface-id $ENI --private-ip-addresses $VIP && log "unassigned $VIP"
  ;;
*) echo "usage: vip.sh prepare|status|remove" >&2; exit 64 ;;
esac
