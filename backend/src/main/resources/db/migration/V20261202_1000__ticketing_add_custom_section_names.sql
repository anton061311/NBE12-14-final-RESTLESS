ALTER TABLE concert_section_prices
    ADD COLUMN display_name VARCHAR(50) NOT NULL DEFAULT '';

UPDATE concert_section_prices price
JOIN (
    SELECT id, ROW_NUMBER() OVER (PARTITION BY concert_id ORDER BY section_label) AS section_number
    FROM concert_section_prices
) ranked ON ranked.id = price.id
SET price.display_name = CHAR(64 + ranked.section_number)
WHERE price.display_name = '';

ALTER TABLE concert_section_prices
    ALTER COLUMN display_name DROP DEFAULT;

ALTER TABLE performance_seats
    ADD COLUMN section_name VARCHAR(50) NULL;
