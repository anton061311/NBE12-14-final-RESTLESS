"""기존 가상 공연장에 구역별 레이아웃 버전과 예매 미리보기 공연·회차를 추가한다."""
import json
import math
from pathlib import Path
import subprocess


def build_layout(capacity):
    rows = {500: 10, 1000: 10, 5000: 20, 10000: 40}[capacity]
    zones = {500: ["1", "2"], 1000: [str(i) for i in range(1, 11)],
             5000: [str(i) for i in range(1, 26)],
             10000: [str(i) for i in range(1, 26)]}[capacity]
    radial_parts = {5000: 2, 10000: 3}.get(capacity, 1)
    part_ranges = []
    start = 0
    for part in range(radial_parts):
        part_rows = rows // radial_parts + (1 if part < rows % radial_parts else 0)
        part_ranges.append((start, start + part_rows, part + 1))
        start += part_rows
    seats = []
    if capacity == 500:
        for row in range(rows):
            zone = "1" if row < 3 else "2"
            for block in range(5):
                for number in range(10):
                    seats.append({"sectionCode": f"P{capacity}{zone}", "sectionLabel": f"{zone}구역",
                                  "rowLabel": str(row + 1), "seatNumber": str(block * 10 + number + 1),
                                  "x": block * 112 + number * 10, "y": 100 + row * 36})
    elif capacity == 1000:
        for zone_index, zone in enumerate(zones):
            for row in range(rows):
                for number in range(10):
                    seats.append({"sectionCode": f"P{capacity}{zone}", "sectionLabel": f"{zone}구역",
                                  "rowLabel": str(row + 1), "seatNumber": str(number + 1),
                                  "x": zone_index * 132 + number * 10, "y": 100 + row * 28})
    else:
        for zone_index, zone in enumerate(zones):
            for row in range(rows):
                for number in range(10):
                    position = zone_index * 10 + number
                    if capacity == 5000:
                        angle = math.radians(165 - position * 150 / 249)
                    else:
                        angle = math.radians(position * 360 / 250)
                    radius = 200 + row * 12
                    part = next(part for first, last, part in part_ranges if first <= row < last)
                    section_zone = str(zone_index // 2 + 1) if capacity == 5000 else zone
                    section_suffix = f"{section_zone}-{part}" if radial_parts > 1 else section_zone
                    section_label = f"{section_suffix}구역"
                    section_code = f"P5000V3{section_zone}{part}" if capacity == 5000 else f"P{capacity}{section_zone}{part if radial_parts > 1 else ''}"
                    seat_number = (zone_index % 2) * 10 + number + 1 if capacity == 5000 else number + 1
                    seats.append({"sectionCode": section_code, "sectionLabel": section_label,
                                  "rowLabel": str(row + 1), "seatNumber": str(seat_number),
                                  "x": round(1000 + radius * math.cos(angle), 2),
                                  "y": round(800 + radius * math.sin(angle), 2)})
    assert len(seats) == capacity
    return seats


repo = Path(__file__).resolve().parents[4]


def sql_string(value):
    return "'" + value.replace("'", "''") + "'"


mysql_command = [
    "docker", "compose", "-f", str(repo / "backend/compose.yaml"), "--profile", "dev",
    "exec", "-T", "mysql", "sh", "-c",
    'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --default-character-set=utf8mb4 --batch --skip-column-names -u"$MYSQL_USER" "$MYSQL_DATABASE" "$@"',
]
sql = [
    "SET NAMES utf8mb4;",
    "SET time_zone = '+00:00';",
    "START TRANSACTION;",
    "SET @seller = (SELECT id FROM users WHERE id=901 AND role='ORGANIZER' AND status='ACTIVE' AND deleted_at IS NULL);",
]

for capacity in (500, 1000, 5000, 10000):
    seats = build_layout(capacity)
    venue_name = "KSPO DOME" if capacity == 500 else f"가상 공연장 {capacity}석"
    address = "서울특별시 송파구 올림픽로 424" if capacity == 500 else "개발용 가상 공연장"
    shape = {500: "직사각형", 1000: "직사각형 전면 무대", 5000: "반원형 전면 무대", 10000: "원형 중앙 무대"}[capacity]
    layout_name = f"{shape} {capacity}석 구역별 미리보기"
    radial_parts = {5000: 2, 10000: 3}.get(capacity, 1)
    section_zones = {
        500: ["1", "2"], 1000: [str(i) for i in range(1, 11)],
        5000: [str(i) for i in range(1, 14)], 10000: [str(i) for i in range(1, 26)],
    }[capacity]
    section_codes = [
        f"P5000V3{zone}{part}" if capacity == 5000 else f"P{capacity}{zone}{part if capacity in (5000, 10000) else ''}"
        for zone in section_zones
        for part in range(1, radial_parts + 1)
    ]
    section_labels = [
        f"{zone}-{part}구역" if capacity in (5000, 10000) else f"{zone}구역"
        for zone in section_zones
        for part in range(1, radial_parts + 1)
    ]
    if capacity in (5000, 10000):
        layout_name += f" · {radial_parts}단 구역"
    if capacity == 5000:
        layout_name += " · 인접 구역 2개 통합"
    concert_title = f"[좌석 배치 미리보기] {capacity}석"
    if capacity in (5000, 10000):
        concert_title += f" · {radial_parts}단 구역"
    if capacity == 5000:
        concert_title += " · 인접 구역 2개 통합"
    encoded = json.dumps(seats, ensure_ascii=False).encode().hex()
    price_insert_with_display_name = (
        "INSERT INTO concert_section_prices (concert_id,section_label,grade,price,display_name) "
        "SELECT @concert,sections.section_label,'R',100000,sections.section_label FROM "
        "(SELECT DISTINCT section_label FROM layout_seats WHERE layout_id=@layout) sections "
        "WHERE NOT EXISTS (SELECT 1 FROM concert_section_prices p "
        "WHERE p.concert_id=@concert AND p.section_label=sections.section_label)"
    )
    price_insert_without_display_name = (
        "INSERT INTO concert_section_prices (concert_id,section_label,grade,price) "
        "SELECT @concert,sections.section_label,'R',100000 FROM "
        "(SELECT DISTINCT section_label FROM layout_seats WHERE layout_id=@layout) sections "
        "WHERE NOT EXISTS (SELECT 1 FROM concert_section_prices p "
        "WHERE p.concert_id=@concert AND p.section_label=sections.section_label)"
    )
    price_insert_sql = (
        "SET @price_insert_sql = IF(EXISTS (SELECT 1 FROM information_schema.columns "
        "WHERE table_schema=DATABASE() AND table_name='concert_section_prices' "
        "AND column_name='display_name'), "
        f"{sql_string(price_insert_with_display_name)}, {sql_string(price_insert_without_display_name)});"
    )
    sql += [
        f"SET @venue = (SELECT id FROM venues WHERE name='{venue_name}' AND address='{address}' ORDER BY id DESC LIMIT 1);",
        f"INSERT INTO venues (name,address,timezone,status,created_at) SELECT '{venue_name}','{address}','Asia/Seoul','ACTIVE',UTC_TIMESTAMP(6) WHERE @venue IS NULL;",
        "SET @venue = COALESCE(@venue,LAST_INSERT_ID());",
    ]
    for code, section_label in zip(section_codes, section_labels):
        sql.append(
            f"INSERT INTO venue_sections (venue_id,code,name,floor,status) "
            f"SELECT @venue,'{code}','{section_label}','1F','ACTIVE' FROM DUAL "
            f"WHERE NOT EXISTS (SELECT 1 FROM venue_sections WHERE venue_id=@venue AND code='{code}');"
        )
    sql += [
        f"SET @layout = (SELECT l.id FROM venue_layouts l WHERE l.venue_id=@venue AND l.layout_code='PREVIEW-{capacity}' "
        f"AND l.name='{layout_name}' AND (SELECT COUNT(*) FROM layout_seats s WHERE s.layout_id=l.id)={capacity} "
        f"ORDER BY l.version DESC LIMIT 1);",
        f"SET @layout_version = COALESCE((SELECT MAX(version)+1 FROM venue_layouts "
        f"WHERE venue_id=@venue AND layout_code='PREVIEW-{capacity}'),1);",
        f"INSERT INTO venue_layouts (venue_id,layout_code,version,name,status,published_at) "
        f"SELECT @venue,'PREVIEW-{capacity}',@layout_version,'{layout_name}','PUBLISHED',UTC_TIMESTAMP(6) FROM DUAL WHERE @layout IS NULL;",
        "SET @layout = COALESCE(@layout,LAST_INSERT_ID());",
        f"SET @seats = CONVERT(0x{encoded} USING utf8mb4);",
        "CREATE TEMPORARY TABLE sample_venue_seats AS SELECT * FROM JSON_TABLE(@seats, '$[*]' COLUMNS (section_code VARCHAR(30) PATH '$.sectionCode', section_label VARCHAR(50) PATH '$.sectionLabel', row_label VARCHAR(10) PATH '$.rowLabel', seat_number VARCHAR(10) PATH '$.seatNumber', pos_x DECIMAL(10,2) PATH '$.x', pos_y DECIMAL(10,2) PATH '$.y')) AS s;",
        "INSERT INTO venue_seats (venue_id,section_id,row_label,seat_number,is_accessible,status) "
        "SELECT @venue,section.id,s.row_label,s.seat_number,FALSE,'ACTIVE' FROM sample_venue_seats s "
        "JOIN venue_sections section ON section.venue_id=@venue AND section.code=s.section_code "
        "WHERE NOT EXISTS (SELECT 1 FROM venue_seats old WHERE old.section_id=section.id AND old.row_label=s.row_label AND old.seat_number=s.seat_number);",
        "INSERT INTO layout_seats (layout_id,venue_seat_id,venue_id,section_label,row_label,seat_number,pos_x,pos_y,is_sellable) "
        "SELECT @layout,seat.id,@venue,s.section_label,s.row_label,s.seat_number,s.pos_x,s.pos_y,TRUE "
        "FROM sample_venue_seats s JOIN venue_sections section ON section.venue_id=@venue AND section.code=s.section_code "
        "JOIN venue_seats seat ON seat.section_id=section.id AND seat.row_label=s.row_label AND seat.seat_number=s.seat_number "
        "WHERE NOT EXISTS (SELECT 1 FROM layout_seats old WHERE old.layout_id=@layout AND old.venue_seat_id=seat.id);",
        "DROP TEMPORARY TABLE sample_venue_seats;",
        f"SET @concert_title = '{concert_title}';",
        "SET @concert = (SELECT id FROM concerts WHERE layout_id=@layout AND title=@concert_title AND deleted_at IS NULL ORDER BY id DESC LIMIT 1);",
        "INSERT INTO concerts (venue_id,seller_id,title,status,created_at,description,period_start_date,period_end_date,duration_minutes,is_published,published_at,layout_id,booking_opens_at,ever_published) "
        "SELECT @venue,@seller,@concert_title,'SCHEDULED',UTC_TIMESTAMP(6),'좌석 배치별 구역과 좌석 미리보기용 로컬 공연',CURDATE(),DATE_ADD(CURDATE(),INTERVAL 14 DAY),120,TRUE,UTC_TIMESTAMP(6),@layout,DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 HOUR),TRUE "
        "FROM DUAL WHERE @concert IS NULL;",
        "SET @concert = COALESCE(@concert,LAST_INSERT_ID());",
        price_insert_sql,
        "PREPARE preview_price_stmt FROM @price_insert_sql;",
        "EXECUTE preview_price_stmt;",
        "DEALLOCATE PREPARE preview_price_stmt;",
        "SET @performance = (SELECT id FROM performances WHERE concert_id=@concert AND deleted_at IS NULL ORDER BY id DESC LIMIT 1);",
        "INSERT INTO performances (concert_id,venue_id,layout_id,starts_at,booking_opens_at,booking_closes_at,max_tickets_per_user,status) "
        "SELECT @concert,@venue,@layout,DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 7 DAY),DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 HOUR),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 6 DAY),4,'SCHEDULED' FROM DUAL WHERE @performance IS NULL;",
        "SET @performance = COALESCE(@performance,LAST_INSERT_ID());",
        "INSERT INTO performance_seats (performance_id,layout_id,venue_seat_id,grade,price,status,current_hold_id) "
        "SELECT @performance,@layout,seat.venue_seat_id,price.grade,price.price,'AVAILABLE',NULL "
        "FROM layout_seats seat JOIN concert_section_prices price ON price.concert_id=@concert AND price.section_label=seat.section_label "
        "WHERE seat.layout_id=@layout AND seat.is_sellable=TRUE "
        "AND NOT EXISTS (SELECT 1 FROM performance_seats old WHERE old.performance_id=@performance AND old.venue_seat_id=seat.venue_seat_id);",
        f"SELECT '{capacity}' AS capacity,@concert AS concert_id,@performance AS performance_id,@venue AS venue_id,@layout AS layout_id,COUNT(*) AS seat_count FROM performance_seats WHERE performance_id=@performance;",
    ]

sql.append("COMMIT;")
subprocess.run(
    mysql_command,
    input="\n".join(sql), text=True, check=True,
)
