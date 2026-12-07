-- 팬미팅 응모 오픈 시각 배정을 한 줄로 세우는 잠금 행 (#808). 기존 행사의 시각은 바꾸지 않는다.
-- 같은 시각 조회는 기존 idx_fan_meeting_events_status_opens (status, entry_opens_at)를 쓴다.
CREATE TABLE fan_meeting_open_slot_lock
(
    id BIGINT NOT NULL,
    CONSTRAINT pk_fan_meeting_open_slot_lock PRIMARY KEY (id)
) ENGINE = InnoDB;

INSERT INTO fan_meeting_open_slot_lock (id) VALUES (1);
