#!/bin/bash
# 데모 ASG 무중단 배포 (#682).
#   perf/asg/deploy.sh <dev 커밋 SHA> [--dry-run]
# 1. 그 커밋의 백엔드 이미지가 만들어졌는지 본다(Backend image 워크플로 성공).
# 2. 지금 ASG 시작 템플릿 판에서 user-data만 바꾼 새 판을 만든다(build-user-data.sh).
# 3. instance refresh를 건다. 최소 정상 100%, 최대 200%라 새 서버가 먼저 뜨고, 수명 주기 훅 안 워밍업이 끝나 InService가 된 뒤에
#    옛 서버를 내린다. 실패하면 AWS가 옛 판으로 되돌린다(AutoRollback). 대수가 0이면 판만 바뀌고 다음에 뜨는 서버부터 쓴다.
# 4. 끝날 때까지 상태를 찍는다. 45분 안에 끝나지 않으면 되돌리기를 요청한다.
# 용량 Lambda 일정이 켜져 있으면 배포 중 대수가 바뀔 수 있어 멈춘다. SSM 일정에 15분 넘게 이어지는 freeze가 있거나 ALLOW_CAPACITY_SCHEDULE=1이면 계속한다.
set -euo pipefail
export AWS_PAGER="" AWS_REGION=${AWS_REGION:-ap-northeast-2}
ASG=${ASG:-fanq-asg}; LT=${LT:-fanq-asg-lt}
REPO_IMAGE=ghcr.io/prgrms-be-devcourse/nbe12-14-final-restless-backend
SHA=${1:?usage: deploy.sh <commit sha> [--dry-run]}; DRY=${2:-}
[[ $SHA =~ ^[0-9a-f]{12,40}$ ]] || { echo "commit sha expected: $SHA" >&2; exit 64; }
IMAGE=$REPO_IMAGE:sha-${SHA:0:12}
HERE=$(cd "$(dirname "$0")" && pwd)
log() { echo "[$(date +%T)] $*"; }

# 1. 이미지
if [[ ${SKIP_IMAGE_CHECK:-0} != 1 ]]; then
  ok=$(gh run list --workflow backend-image.yml --limit 100 --json headSha,conclusion,event \
    --jq "[.[] | select(.headSha | startswith(\"${SHA:0:12}\")) | select(.conclusion == \"success\" and .event != \"pull_request\")] | length")
  [[ $ok -ge 1 ]] || { echo "no successful Backend image run for ${SHA:0:12}. SKIP_IMAGE_CHECK=1 to skip" >&2; exit 3; }
fi
log "image $IMAGE"

# 2. ASG 상태
read -r CUR_VER DESIRED MIN MAX < <(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names $ASG \
  --query 'AutoScalingGroups[0].[LaunchTemplate.Version,DesiredCapacity,MinSize,MaxSize]' --output text)
[[ $CUR_VER =~ ^[0-9]+$ ]] || { echo "ASG must pin a launch template version, got $CUR_VER" >&2; exit 3; }
busy=$(aws autoscaling describe-instance-refreshes --auto-scaling-group-name $ASG --max-records 5 \
  --query "length(InstanceRefreshes[?contains(['Pending','InProgress','Cancelling','RollbackInProgress','Baking'], Status)])" --output text)
[[ $busy == 0 ]] || { echo "an instance refresh is already running" >&2; exit 3; }
sched=$(aws scheduler list-schedules --query "Schedules[?Name=='fanq-asg-capacity-tick'].State | [0]" --output text 2>/dev/null || echo unknown)
# 일정이 켜져 있어도 SSM 일정에 지금부터 15분 넘게 이어지는 freeze가 있으면 Lambda가 대수를 바꾸지 않으니 통과한다
frozen=$(aws ssm get-parameter --name /fanq/asg/schedule --query Parameter.Value --output text 2>/dev/null | python3 -c '
import datetime as d, json, sys
try: f = json.load(sys.stdin).get("freeze", [])
except Exception: f = []
t = lambda s: d.datetime.fromisoformat(s.replace("Z", "+00:00"))
now = d.datetime.now(d.timezone.utc)
print(int(any(t(x["from"]) <= now and t(x["to"]) >= now + d.timedelta(minutes=15) for x in f)))' || echo 0)
[[ $sched != ENABLED || $frozen == 1 || ${ALLOW_CAPACITY_SCHEDULE:-0} == 1 ]] || { echo "capacity schedule is ENABLED and no freeze covers the next 15 min. Add a freeze to /fanq/asg/schedule or ALLOW_CAPACITY_SCHEDULE=1" >&2; exit 3; }
(( DESIRED * 2 <= MAX )) || log "warning: desired $DESIRED x 2 > max $MAX. Not tested: the refresh may replace fewer instances at a time"
log "asg $ASG version $CUR_VER desired $DESIRED min $MIN max $MAX capacity-schedule $sched frozen $frozen"

# 3. 새 시작 템플릿 판
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
bash "$HERE/build-user-data.sh" "$IMAGE" "$W/user-data.sh"
python3 -c "import base64,json,sys; print(json.dumps({'UserData': base64.b64encode(open(sys.argv[1],'rb').read()).decode()}))" "$W/user-data.sh.gz" > "$W/lt.json"
PREFS='{"MinHealthyPercentage":100,"MaxHealthyPercentage":200,"InstanceWarmup":60,"SkipMatching":true,"AutoRollback":true}'
if [[ $DRY == --dry-run ]]; then
  log "dry run: would create $LT version from $CUR_VER with image $IMAGE and start a refresh with $PREFS"
  exit 0
fi
NEW_VER=$(aws ec2 create-launch-template-version --launch-template-name $LT --source-version "$CUR_VER" \
  --version-description "deploy sha-${SHA:0:12} (#682)" --launch-template-data "file://$W/lt.json" \
  --query 'LaunchTemplateVersion.VersionNumber' --output text)
log "created $LT version $NEW_VER (rollback: version $CUR_VER)"

# 4. instance refresh
RID=$(aws autoscaling start-instance-refresh --auto-scaling-group-name $ASG \
  --desired-configuration "{\"LaunchTemplate\":{\"LaunchTemplateName\":\"$LT\",\"Version\":\"$NEW_VER\"}}" \
  --preferences "$PREFS" --query InstanceRefreshId --output text)
log "instance refresh $RID started"
deadline=$(( $(date +%s) + ${REFRESH_TIMEOUT_SECONDS:-2700} ))
while :; do
  read -r st pct reason < <(aws autoscaling describe-instance-refreshes --auto-scaling-group-name $ASG --instance-refresh-ids "$RID" \
    --query 'InstanceRefreshes[0].[Status,PercentageComplete,StatusReason]' --output text)
  log "refresh $st ${pct}% ${reason}"
  case $st in
    Successful) log "deployed $IMAGE as $LT version $NEW_VER"; exit 0 ;;
    Failed|Cancelled|RollbackSuccessful|RollbackFailed) log "refresh ended: $st. ASG version is now $(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names $ASG --query 'AutoScalingGroups[0].LaunchTemplate.Version' --output text)"; exit 1 ;;
  esac
  if (( $(date +%s) > deadline )); then
    log "timeout, requesting rollback"; aws autoscaling rollback-instance-refresh --auto-scaling-group-name $ASG >/dev/null || true
    deadline=$(( $(date +%s) + 1800 ))
  fi
  sleep 15
done
