-- Serialize new opening-time assignments without rewriting legacy duplicates.
CREATE TABLE concert_booking_open_lock (
    id BIGINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO concert_booking_open_lock (id) VALUES (1);
CREATE INDEX idx_concerts_booking_open_deleted ON concerts (booking_opens_at, deleted_at);
