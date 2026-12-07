-- Serialize auction schedule validation and creation across application instances.
CREATE TABLE auction_schedule_locks (
    id BIGINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO auction_schedule_locks (id) VALUES (1);
