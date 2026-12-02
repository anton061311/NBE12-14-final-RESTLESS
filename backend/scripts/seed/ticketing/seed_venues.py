"""공연 등록용 공연장과 가상 좌석 배치를 로컬 개발 DB에 추가한다."""
import json
import math
from pathlib import Path
import subprocess

repo = Path(__file__).resolve().parents[4]
statements = ["SET NAMES utf8mb4;", "START TRANSACTION;"]
for capacity, rows, per_section in [(500, 10, 10), (1000, 10, 10), (5000, 20, 10), (10000, 40, 10)]:
    seats = []
    if capacity == 500:
        # 위쪽 1/3은 A구역, 아래쪽 나머지는 B구역으로 배치한다.
        top_rows = max(1, rows // 3)
        # 구역을 A/B 두 개로 합쳐도 좌석은 기존처럼 5개 분단으로 유지한다.
        block_count = 5
        seat_pitch = 10
        block_gap = 12
        for row in range(rows):
            section = 'A' if row < top_rows else 'B'
            for block in range(block_count):
                for number in range(per_section):
                    seat_number = block * per_section + number + 1
                    x = block * (per_section * seat_pitch + block_gap) + number * seat_pitch
                    y = 100 + row * 36
                    seats.append({'section': section, 'row': str(row + 1), 'number': str(seat_number),
                                  'x': round(x, 2), 'y': round(y, 2)})
    elif capacity == 1000:
        # 10개 구역에 100석씩 나누고, 각 구역 경계에 통로 간격을 둔다.
        for section in range(10):
            for row in range(rows):
                for number in range(per_section):
                    x = section * (per_section * 10 + 32) + number * 10
                    y = 100 + row * 28
                    seats.append({'section': chr(65 + section), 'row': str(row + 1), 'number': str(number + 1),
                                  'x': round(x, 2), 'y': round(y, 2)})
    elif capacity == 5000:
        # 25개 방사형 구역에 200석씩 배치한다.
        for section in range(25):
            for row in range(rows):
                for number in range(per_section):
                    position = section * per_section + number
                    angle = math.radians(165 - position * 150 / (25 * per_section - 1))
                    radius = 200 + row * 12
                    x, y = 1000 + radius * math.cos(angle), 800 + radius * math.sin(angle)
                    seats.append({'section': chr(65 + section), 'row': str(row + 1), 'number': str(number + 1),
                                  'x': round(x, 2), 'y': round(y, 2)})
    elif capacity == 10000:
        # 25개 원형 구역에 400석씩 배치한다.
        for section in range(25):
            for row in range(rows):
                for number in range(per_section):
                    position = section * per_section + number
                    angle = math.radians(position * 360 / (25 * per_section))
                    radius = 200 + row * 12
                    x, y = 1000 + radius * math.cos(angle), 800 + radius * math.sin(angle)
                    seats.append({'section': chr(65 + section), 'row': str(row + 1), 'number': str(number + 1),
                                  'x': round(x, 2), 'y': round(y, 2)})
    assert len(seats) == capacity
    shape = {500: '직사각형 전면 무대', 1000: '직사각형 전면 무대', 5000: '반원형 전면 무대', 10000: '원형 중앙 무대'}[capacity]
    encoded = json.dumps(seats).encode().hex()
    statements += [
        f"INSERT INTO venues (name,address,timezone,status,created_at) VALUES ('{'KSPO DOME' if capacity == 500 else f'가상 공연장 {capacity}석'}','{'서울특별시 송파구 올림픽로 424' if capacity == 500 else '개발용 가상 공연장'}','Asia/Seoul','ACTIVE',UTC_TIMESTAMP(6));",
        'SET @venue = LAST_INSERT_ID();',
        f"INSERT INTO venue_layouts (venue_id,layout_code,version,name,status,published_at) VALUES (@venue,'LOCAL-{capacity}',1,'{shape} {capacity}석 가상 배치','PUBLISHED',UTC_TIMESTAMP(6));",
        'SET @layout = LAST_INSERT_ID();',
        "INSERT INTO venue_sections (venue_id,code,name,floor,status) VALUES " + ','.join(f"(@venue,'{c}','{c}구역','1F','ACTIVE')" for c in {500: 'AB', 1000: 'ABCDEFGHIJ', 5000: 'ABCDEFGHIJKLMNOPQRSTUVWXY', 10000: 'ABCDEFGHIJKLMNOPQRSTUVWXY'}[capacity]) + ';',
        f"SET @seats = CONVERT(0x{encoded} USING utf8mb4);",
        "CREATE TEMPORARY TABLE sample_venue_seats AS SELECT * FROM JSON_TABLE(@seats, '$[*]' COLUMNS (section_code VARCHAR(10) PATH '$.section', row_label VARCHAR(10) PATH '$.row', seat_number VARCHAR(10) PATH '$.number', pos_x DECIMAL(10,2) PATH '$.x', pos_y DECIMAL(10,2) PATH '$.y')) AS s;",
        "INSERT INTO venue_seats (venue_id,section_id,row_label,seat_number,is_accessible,status) SELECT @venue,v.id,s.row_label,s.seat_number,FALSE,'ACTIVE' FROM sample_venue_seats s JOIN venue_sections v ON v.venue_id=@venue AND v.code=s.section_code;",
        "INSERT INTO layout_seats (layout_id,venue_seat_id,venue_id,section_label,row_label,seat_number,pos_x,pos_y,is_sellable) SELECT @layout,vs.id,@venue,v.name,s.row_label,s.seat_number,s.pos_x,s.pos_y,TRUE FROM sample_venue_seats s JOIN venue_sections v ON v.venue_id=@venue AND v.code=s.section_code JOIN venue_seats vs ON vs.venue_id=@venue AND vs.section_id=v.id AND vs.row_label=s.row_label AND vs.seat_number=s.seat_number;",
        'DROP TEMPORARY TABLE sample_venue_seats;',
        f"SELECT {capacity} AS expected_seats,@venue AS venue_id,@layout AS layout_id,COUNT(*) AS actual_seats FROM layout_seats WHERE layout_id=@layout;",
    ]
statements.append('COMMIT;')
subprocess.run(['docker', 'compose', '-f', str(repo / 'backend/compose.yaml'), '--profile', 'dev', 'exec', '-T', 'mysql', 'sh', '-c', 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --default-character-set=utf8mb4 --batch -u"$MYSQL_USER" "$MYSQL_DATABASE"'], input='\n'.join(statements), text=True, check=True)
