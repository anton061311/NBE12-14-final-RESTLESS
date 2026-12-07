package com.restless.drop.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.domain.DropStatus;
import com.restless.drop.infrastructure.DropRepository;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * One opening time belongs to at most one non-cancelled drop (#807). Admin and organizer registrations both pass here.
 * The caller runs in READ COMMITTED so the duplicate check sees registrations committed while it waited for the lock.
 */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
class DropOpenTimeGuard {
    private static final long SLOT_SECONDS = 1800;

    private final JdbcTemplate jdbc;
    private final DropRepository drops;

    static void requireHalfHour(Instant opensAt) {
        if (opensAt.getNano() != 0 || Math.floorMod(opensAt.getEpochSecond(), SLOT_SECONDS) != 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "오픈 시각은 00분이나 30분만 고를 수 있습니다.");
        }
    }

    /** Holds the single lock row until the caller commits or rolls back, so servers register one opening time at a time. */
    void lockAndRequireFree(Instant opensAt) {
        jdbc.queryForObject("SELECT id FROM drop_open_time_lock WHERE id = 1 FOR UPDATE", Long.class);
        if (drops.existsByOpensAtAndStatusNot(opensAt, DropStatus.CANCELLED)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "이미 다른 드롭이 사용하는 오픈 시각입니다.");
        }
    }
}
