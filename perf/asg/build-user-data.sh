#!/bin/bash
# 시작 템플릿 user-data 만들기 (#682).
#   perf/asg/build-user-data.sh <이미지> <출력 경로>
#   예: perf/asg/build-user-data.sh ghcr.io/prgrms-be-devcourse/nbe12-14-final-restless-backend:sha-51ccf2aafec9 /tmp/ud.sh
# user-data.sh의 __IMAGE__에 이미지를, __WARMUP_FILES__에 perf/warmup 파일을 heredoc으로 채운다.
# 시작 템플릿 user-data 상한이 16KB라 워밍업 파일의 줄 전체 주석은 빼고, 결과를 gzip으로도 만든다(<출력>.gz).
# 시작 템플릿에는 .gz를 올린다. cloud-init이 풀어서 실행한다. 상한은 gzip 크기에 걸린다.
set -euo pipefail
IMAGE=${1:?image}; OUT=${2:?output path}
[[ $IMAGE =~ ^ghcr\.io/prgrms-be-devcourse/nbe12-14-final-restless-backend:sha-[0-9a-f]{12}$ ]] || { echo "unexpected image: $IMAGE" >&2; exit 64; }
HERE=$(cd "$(dirname "$0")" && pwd); SRC=$HERE/../warmup
FILES=(warmup.sh warmup.js create-targets.sql hide-targets.sql checks.sh)
for f in "${FILES[@]}"; do [[ -s $SRC/$f ]] || { echo "missing $SRC/$f" >&2; exit 1; }; done
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
for f in create-targets.sql hide-targets.sql; do grep -v '^[[:space:]]*--' "$SRC/$f" > "$T/$f"; done
grep -v '^[[:space:]]*//' "$SRC/warmup.js" > "$T/warmup.js"
for f in warmup.sh checks.sh; do awk 'NR==1 || !/^[[:space:]]*#/' "$SRC/$f" > "$T/$f"; done
for f in "${FILES[@]}"; do
  ! grep -q '^WARMUP_EOF$' "$T/$f" || { echo "delimiter in $f" >&2; exit 1; }
  { printf "  cat > \$wd/%s <<'WARMUP_EOF'\n" "$f"; cat "$T/$f"; printf 'WARMUP_EOF\n'; } >> "$T/bundle"
done
python3 - "$HERE/user-data.sh" "$OUT" "$IMAGE" "$T/bundle" <<'PY'
import sys
tmpl, out, image, bundle = sys.argv[1:]
s = open(tmpl).read()
assert s.count("__IMAGE__") == 1 and s.count("__WARMUP_FILES__") == 1, "template markers"
s = s.replace("IMAGE=__IMAGE__", "IMAGE=" + image).replace("__WARMUP_FILES__\n", open(bundle).read())
open(out, "w").write(s)
PY
bash -n "$OUT"
gzip -9nc "$OUT" > "$OUT.gz"
size=$(wc -c < "$OUT.gz" | tr -d ' ')
echo "$OUT $(wc -c < "$OUT" | tr -d ' ') bytes, $OUT.gz $size bytes"
(( size < 16384 )) || { echo "user-data over 16KB" >&2; exit 2; }
