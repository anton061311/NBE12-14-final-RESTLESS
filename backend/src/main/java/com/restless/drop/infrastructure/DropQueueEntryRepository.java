package com.restless.drop.infrastructure;

import com.restless.drop.domain.Drop;
import com.restless.drop.domain.DropQueueEntry;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface DropQueueEntryRepository extends JpaRepository<DropQueueEntry, Long> {
    interface Latest {
        DropQueueEntry getEntry();
        Drop getSale();
    }

    @Query("""
            select e as entry, d as sale from DropQueueEntry e join Drop d on d.id = e.dropId
            where e.dropId = :dropId and e.userId = :userId order by e.id desc limit 1
            """)
    Optional<Latest> latest(Long dropId, Long userId);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE drop_queue_entries SET last_seen_at=:now
            WHERE id=:id AND status='WAITING' AND last_seen_at >= :cutoff AND last_seen_at < :dueBefore
            """, nativeQuery = true)
    int recordHeartbeat(long id, Instant now, Instant cutoff, Instant dueBefore);

    /**
     * Locks only the member's latest row, by primary key (#516). A locking range read on (drop_id, user_id) also
     * locked the neighbouring member's row when this member had none, so a first entry waited for the neighbour's
     * uncommitted entry. Callers run in READ COMMITTED and hold the member's purchase slot lock, so the plain read
     * sees the member's latest committed row and no newer row can be inserted before the lock. The locked read
     * returns the row's latest committed state.
     */
    default Optional<DropQueueEntry> lockLatest(Long dropId, Long userId) {
        return latestId(dropId, userId).flatMap(this::lockById);
    }

    @Query(value = "SELECT id FROM drop_queue_entries WHERE drop_id=:dropId AND user_id=:userId ORDER BY id DESC LIMIT 1", nativeQuery = true)
    Optional<Long> latestId(Long dropId, Long userId);

    @Query(value = "SELECT * FROM drop_queue_entries WHERE id=:id FOR UPDATE", nativeQuery = true)
    Optional<DropQueueEntry> lockById(Long id);

    @Query(value = "SELECT DISTINCT variant_id FROM drop_queue_entries WHERE status IN ('WAITING','ADMITTED')", nativeQuery = true)
    List<Long> liveVariantIds();

    @Query(value = "SELECT * FROM drop_queue_entries WHERE variant_id=:variantId AND status='WAITING' ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<DropQueueEntry> lockWaiting(Long variantId, int batch);

    // Both reads use the #377 covering index for id order and heartbeat filtering.
    @Query(value = """
            SELECT id FROM drop_queue_entries USE INDEX (ix_drop_queue_sku_position)
            WHERE variant_id=:variantId AND status='WAITING' AND last_seen_at >= :cutoff
            ORDER BY id""", nativeQuery = true)
    List<Long> waitingIds(Long variantId, Instant cutoff);

    @Query(value = """
            SELECT COUNT(*) FROM drop_queue_entries USE INDEX (ix_drop_queue_sku_position)
            WHERE variant_id=:variantId AND status='WAITING' AND id > :last AND id <= :id
              AND last_seen_at >= :cutoff""", nativeQuery = true)
    long countWaitingTail(Long variantId, long last, long id, Instant cutoff);

    @Query(value = "SELECT COUNT(*) FROM drop_queue_entries WHERE variant_id=:variantId AND status='ADMITTED' AND admitted_until > :now", nativeQuery = true)
    long validGrantCount(Long variantId, Instant now);

    /**
     * Locks up to {@code batch} live rows of a sold-out SKU for closing: WAITING first, then ADMITTED (#519).
     * One query over both statuses had to sort the two index ranges by id, so it read and locked every live row of
     * the SKU to return one batch, and heartbeats on rows outside the batch waited for the closing transaction.
     * Each query below reads one status in index order and stops at its limit.
     */
    default List<DropQueueEntry> lockLive(Long variantId, int batch) {
        var rows = new java.util.ArrayList<>(lockLiveByStatus(variantId, "WAITING", batch));
        if (rows.size() < batch) rows.addAll(lockLiveByStatus(variantId, "ADMITTED", batch - rows.size()));
        return rows;
    }

    String LOCK_LIVE_BY_STATUS = """
            SELECT * FROM drop_queue_entries FORCE INDEX (ix_drop_queue_sku_order)
            WHERE variant_id=:variantId AND status=:status ORDER BY id LIMIT :batch FOR UPDATE""";

    @Query(value = LOCK_LIVE_BY_STATUS, nativeQuery = true)
    List<DropQueueEntry> lockLiveByStatus(Long variantId, String status, int batch);

    @Query(value = "SELECT * FROM drop_queue_entries WHERE variant_id=:variantId AND status='ADMITTED' AND admitted_until <= :now ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<DropQueueEntry> lockExpiredAdmitted(Long variantId, Instant now, int batch);

    @Query(value = "SELECT * FROM drop_queue_entries WHERE variant_id=:variantId AND status='WAITING' AND (:onSale = false OR last_seen_at < :cutoff) ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<DropQueueEntry> lockStaleWaiting(Long variantId, boolean onSale, Instant cutoff, int batch);

    @Query(value = "SELECT COUNT(*) FROM drop_queue_entries WHERE status='WAITING' AND last_seen_at >= :cutoff", nativeQuery = true)
    long waitingCount(Instant cutoff);

    /**
     * Rows of [variant_id, available, live WAITING, valid unused ADMITTED] for the drop's active SKUs, in one statement
     * (#660). Read only to close new entries when demand covers stock; it never decides an admission or a hold.
     * WAITING uses the #377 covering index and the same heartbeat cutoff as queue positions.
     */
    @Query(value = """
            SELECT v.id,
                (SELECT CAST(COALESCE(SUM(b.available_quantity), 0) AS SIGNED)
                   FROM drop_inventory_buckets b WHERE b.variant_id = v.id),
                (SELECT COUNT(*) FROM drop_queue_entries q USE INDEX (ix_drop_queue_sku_position)
                   WHERE q.variant_id = v.id AND q.status = 'WAITING' AND q.last_seen_at >= :cutoff),
                (SELECT COUNT(*) FROM drop_queue_entries q
                   WHERE q.variant_id = v.id AND q.status = 'ADMITTED' AND q.admitted_until > :now)
            FROM drop_variants v WHERE v.drop_id = :dropId AND v.is_active = TRUE
            """, nativeQuery = true)
    List<Object[]> entryDemandOfDrop(Long dropId, Instant now, Instant cutoff);
}
