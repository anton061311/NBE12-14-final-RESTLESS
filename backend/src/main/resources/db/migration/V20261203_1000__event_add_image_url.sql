-- 공연과 팬미팅의 대표 이미지 URL (#796). 업로드 없이 URL 문자열만 저장한다.
-- NULL이면 이미지가 없고 화면이 기본 포스터를 보여 준다. 기존 행은 NULL로 남는다.
-- 경매는 기존 auction_images 테이블에 display_order = 0인 행 하나로 저장하므로 바꾸지 않는다.
ALTER TABLE concerts ADD COLUMN image_url VARCHAR(500) NULL;
ALTER TABLE fan_meeting_events ADD COLUMN image_url VARCHAR(500) NULL;
