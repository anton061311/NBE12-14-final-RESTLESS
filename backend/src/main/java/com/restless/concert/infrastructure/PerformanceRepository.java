package com.restless.concert.infrastructure;

import com.restless.concert.domain.Performance;
import com.restless.concert.application.dto.TicketSeatDescription;
import com.restless.concert.application.dto.TicketNotificationPerformance;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PerformanceRepository extends JpaRepository<Performance, Long> {

    List<Performance> findAllByConcertIdAndDeletedAtIsNullOrderByStartsAtAsc(Long concertId);

    /** 공연 목록의 판매 상태 계산용. 취소 회차는 호출자가 거른다. */
    List<Performance> findAllByConcertIdInAndDeletedAtIsNull(Collection<Long> concertIds);

    /** 공개 공연의 회차일 때만 값이 있다. 존재·공개 확인과 값 조회를 쿼리 한 번으로 한다. */
    @Query("select p.layoutId from Performance p join Concert c on c.id = p.concertId "
            + "where p.id = :id and p.deletedAt is null and c.deletedAt is null and c.published = true")
    Optional<Long> findPublishedLayoutId(@Param("id") Long id);

    /** 공개 공연의 회차일 때만 값이 있다. 존재·공개 확인과 값 조회를 쿼리 한 번으로 한다. */
    @Query("select p.concertId from Performance p where p.id = :id and p.deletedAt is null")
    Optional<Long> findConcertId(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Performance p where p.id = :id and p.deletedAt is null")
    Optional<Performance> findLockedById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from Performance p where p.id = :id and p.deletedAt is null and p.status <> 'CANCELLED'")
    Optional<Performance> findSharedById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from Performance p where p.id = :id and p.deletedAt is null")
    Optional<Performance> findSharedForExistingReservation(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Performance p where p.concertId = :concertId and p.deletedAt is null order by p.id")
    List<Performance> findAllLockedByConcertId(@Param("concertId") Long concertId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Performance p where p.concertId = :concertId order by p.id")
    List<Performance> findAllLockedIncludingDeletedByConcertId(@Param("concertId") Long concertId);
    @Query("""
            select new com.restless.concert.application.dto.TicketSeatDescription(
                p.id, p.layoutId, c.id, c.title, p.startsAt, v.timezone, p.venueId, l.id.venueSeatId,
                l.sectionLabel, l.rowLabel, l.seatNumber)
            from Performance p join Concert c on c.id = p.concertId
                join Venue v on v.id = p.venueId
                join LayoutSeat l on l.id.layoutId = p.layoutId
            where p.id in :performanceIds and l.id.venueSeatId in :venueSeatIds
            """)
    List<TicketSeatDescription> findTicketSeatDescriptions(@Param("performanceIds") Collection<Long> performanceIds,
                                                          @Param("venueSeatIds") Collection<Long> venueSeatIds);

    @Query("select new com.restless.concert.application.dto.TicketNotificationPerformance(c.title, p.startsAt, v.timezone) "
            + "from Performance p join Concert c on c.id = p.concertId join Venue v on v.id = p.venueId where p.id = :id")
    Optional<TicketNotificationPerformance> findNotificationInfo(@Param("id") Long id);
}
