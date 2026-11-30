-- 경매·크레딧 사건을 회원 알림함에 기록한다. 알림 종류는 다른 도메인에서도 추가할 수 있어 CHECK를 두지 않는다.
CREATE TABLE notifications
(
    notification_id BIGINT       NOT NULL AUTO_INCREMENT,
    user_id         BIGINT       NOT NULL,
    type            VARCHAR(50)  NOT NULL,
    title           VARCHAR(150) NOT NULL,
    body            VARCHAR(500) NOT NULL,
    target_type     VARCHAR(30)  NOT NULL,
    target_id       BIGINT       NOT NULL,
    event_key       VARCHAR(160) NOT NULL,
    collapse_key    VARCHAR(160) NULL,
    occurred_at     DATETIME(6)  NOT NULL,
    read_at         DATETIME(6)  NULL,
    created_at      DATETIME(6)  NOT NULL,
    updated_at      DATETIME(6)  NOT NULL,
    CONSTRAINT pk_notifications PRIMARY KEY (notification_id),
    CONSTRAINT fk_notifications_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT uk_notifications_user_event_key UNIQUE (user_id, event_key),
    CONSTRAINT uk_notifications_user_collapse_key UNIQUE (user_id, collapse_key),
    INDEX idx_notifications_user_occurred (user_id, occurred_at),
    INDEX idx_notifications_user_read (user_id, read_at),
    INDEX idx_notifications_created (created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;
