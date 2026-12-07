package com.restless.auction.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class AuctionScheduleGuard {

    private final JdbcTemplate jdbc;

    @Value("${restless.auction.schedule-guard.enabled:true}")
    private boolean enabled;

    @Value("${restless.auction.schedule-guard.gap:30m}")
    private Duration gap;

    /** 등록·수정 트랜잭션이 끝날 때까지 새 일정 검사를 직렬화한다. */
    public void lock() {
        if (enabled) {
            jdbc.queryForObject("SELECT id FROM auction_schedule_locks WHERE id=1 FOR UPDATE", Long.class);
        }
    }

    public void validate(Instant startsAt, Instant endsAt, Long excludedAuctionId) {
        if (!enabled || startsAt == null || endsAt == null) return;

        Instant earliestOtherEnd = startsAt.minus(gap);
        Instant latestOtherStart = endsAt.plus(gap);
        String sql = """
                SELECT COUNT(*) FROM auctions
                WHERE status IN ('SCHEDULED', 'OPEN')
                  AND starts_at < ? AND ends_at > ?
                """ + (excludedAuctionId == null ? "" : " AND auction_id <> ?");
        Object[] parameters = excludedAuctionId == null
                ? new Object[] {Timestamp.from(latestOtherStart), Timestamp.from(earliestOtherEnd)}
                : new Object[] {Timestamp.from(latestOtherStart), Timestamp.from(earliestOtherEnd), excludedAuctionId};
        Integer conflicts = jdbc.queryForObject(sql, Integer.class, parameters);
        if (conflicts != null && conflicts > 0) {
            throw new BusinessException(ErrorCode.AUCTION_SCHEDULE_CONFLICT);
        }
    }
}
