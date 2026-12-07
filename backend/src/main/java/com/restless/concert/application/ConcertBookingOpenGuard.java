package com.restless.concert.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import java.sql.Timestamp;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ConcertBookingOpenGuard {
    private final JdbcTemplate jdbc;

    /** Acquire before concert locks; retain until the caller commits or rolls back. */
    public void lock() {
        jdbc.queryForObject("SELECT id FROM concert_booking_open_lock WHERE id=1 FOR UPDATE", Long.class);
    }

    public void validate(Instant opensAt, Long excludedId) {
        if (opensAt == null) return;
        if (opensAt.getNano() != 0 || Math.floorMod(opensAt.getEpochSecond(), 1800) != 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "예매 오픈 시각은 30분 단위로 설정해 주세요.");
        }
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM concerts WHERE deleted_at IS NULL AND status <> 'CANCELLED' AND booking_opens_at=? AND (? IS NULL OR id<>?)",
                Long.class, Timestamp.from(opensAt), excludedId, excludedId);
        if (count != null && count > 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "이미 다른 공연이 사용하는 예매 오픈 시각입니다.");
        }
    }
}
