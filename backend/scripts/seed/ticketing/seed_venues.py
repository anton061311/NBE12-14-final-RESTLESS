"""폐기된 레거시 시드. 중복 배치 생성을 막기 위해 DB를 변경하지 않는다."""
import sys


print(
    "이 시드 스크립트는 폐기되었습니다. "
    "공연장·좌석 배치·예시 공연은 bash backend/scripts/seed/ticketing/seed.sh를 사용하세요.",
    file=sys.stderr,
)
sys.exit(1)
