package com.restless.drop;

import com.restless.drop.application.DropAdminService;
import com.restless.drop.application.dto.CreateDropRequest;
import com.restless.drop.application.dto.DropCatalogResponse.Admin;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Registration rejects an opening time another non-cancelled drop already uses, and accepts only 00 or 30 minutes (#807).
 * Tests that share one database still need drops at arbitrary times, so they register at a unique slot and then move the period.
 */
public final class DropOpenSlots {
    /** KST 2200-01-01 08:00. Far past any test clock, so a test drop never meets a real one. */
    private static final Instant FIRST = Instant.parse("2199-12-31T23:00:00Z");
    /** KST 08:00 to 21:30, inside the organizer window too. */
    private static final int SLOTS_PER_DAY = 28;
    private static final AtomicLong NEXT = new AtomicLong();

    private DropOpenSlots() {
    }

    /** A free opening time, unique within this JVM. */
    public static Instant next() {
        long n = NEXT.getAndIncrement();
        return FIRST.plus(Duration.ofDays(n / SLOTS_PER_DAY)).plus(Duration.ofMinutes(30 * (n % SLOTS_PER_DAY)));
    }

    /** Admin registration at a free slot, then the requested period. Registration rules are tested on their own. */
    public static Admin create(DropAdminService admin, JdbcTemplate jdbc, CreateDropRequest request) {
        Instant slot = next();
        Admin created = admin.create(new CreateDropRequest(request.title(), request.description(), request.imageUrl(),
                slot, slot.plus(Duration.ofHours(1)), request.variants()));
        movePeriod(jdbc, created.dropId(), request.opensAt(), request.closesAt());
        return created;
    }

    public static void movePeriod(JdbcTemplate jdbc, Long dropId, Instant opensAt, Instant closesAt) {
        jdbc.update("UPDATE drops SET opens_at = ?, closes_at = ? WHERE id = ?",
                Timestamp.from(opensAt), Timestamp.from(closesAt), dropId);
    }
}
