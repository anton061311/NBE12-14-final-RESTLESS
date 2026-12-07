-- Serialize drop registrations that pick an opening time (#807). Legacy duplicates stay as they are.
CREATE TABLE drop_open_time_lock (
    id BIGINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO drop_open_time_lock (id) VALUES (1);
CREATE INDEX idx_drops_opens_at ON drops (opens_at);
