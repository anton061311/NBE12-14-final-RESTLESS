-- 로컬 팬미팅 시드. 공통 계정(seed.sh가 먼저 넣는다)을 쓴다.
--
-- 팬미팅 1~3 응모 예정. 응모는 하루, 이틀, 사흘 뒤에 10분 동안 열린다.
-- 응모, 추첨, 결제 행은 넣지 않는다. 화면에서 직접 만든다.
-- 시각 규칙은 FanMeetingEvent와 같다. 응모 마감은 오픈 10분 뒤, 팬미팅은 마감 48시간 뒤 이후,
-- 추가 합격 마감은 팬미팅 24시간 전이다.
-- 포스터는 frontend/public/posters/의 임시 그림이다.

SET @seed_now = UTC_TIMESTAMP(6);

INSERT INTO fan_meeting_events (event_id, organizer_id, title, status, entry_opens_at, entry_closes_at,
                                opens_at_public, first_notice_scheduled_at, winner_limit, reserve_limit,
                                fee_amount, meeting_at, promotion_closes_at, closed_at, image_url,
                                created_at, updated_at)
VALUES (1, 901, 'NOVA:LINE 데뷔 3주년 팬미팅', 'SCHEDULED',
        @seed_now + INTERVAL 1 DAY, @seed_now + INTERVAL 1 DAY + INTERVAL 10 MINUTE, TRUE, @seed_now,
        30, 10, 55000, @seed_now + INTERVAL 8 DAY, @seed_now + INTERVAL 7 DAY, NULL,
        '/posters/fanmeeting-1.svg', @seed_now, @seed_now),
       (2, 902, 'NOVA:LINE 백스테이지 팬미팅', 'SCHEDULED',
        @seed_now + INTERVAL 2 DAY, @seed_now + INTERVAL 2 DAY + INTERVAL 10 MINUTE, TRUE, @seed_now,
        30, 10, 55000, @seed_now + INTERVAL 9 DAY, @seed_now + INTERVAL 8 DAY, NULL,
        '/posters/fanmeeting-2.svg', @seed_now, @seed_now),
       (3, 903, 'NOVA:LINE 하이터치 팬미팅', 'SCHEDULED',
        @seed_now + INTERVAL 3 DAY, @seed_now + INTERVAL 3 DAY + INTERVAL 10 MINUTE, TRUE, @seed_now,
        30, 10, 0, @seed_now + INTERVAL 10 DAY, @seed_now + INTERVAL 9 DAY, NULL,
        '/posters/fanmeeting-3.svg', @seed_now, @seed_now);
