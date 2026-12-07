package com.restless.fanmeeting.infrastructure;

import com.restless.fanmeeting.domain.FanMeetingEvent;
import com.restless.fanmeeting.domain.FanMeetingStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 행사 Repository. */
public interface FanMeetingEventRepository extends JpaRepository<FanMeetingEvent, Long> {

    @Query("select e.title from FanMeetingEvent e where e.id = :id")
    Optional<String> findTitleById(@Param("id") Long id);

    /** 오픈 시각 배정을 한 줄로 세우는 잠금 행을 잡는다. 트랜잭션이 끝날 때 풀린다. */
    @Query(value = "SELECT id FROM fan_meeting_open_slot_lock WHERE id = 1 FOR UPDATE", nativeQuery = true)
    Long lockOpenSlots();

    /**
     * excludedId가 아닌 오픈 전·응모 중 행사가 이 오픈 시각을 쓰는지. 생성은 excludedId에 0을 넘긴다.
     * 수정은 자기 행사를 빼야 한다. 이 조회 전에 Hibernate가 새 시각으로 바꾼 자기 행사를 먼저 저장(flush)한다.
     */
    @Query("""
            select count(e) > 0 from FanMeetingEvent e
             where e.entryOpensAt = :opensAt
               and e.status in (com.restless.fanmeeting.domain.FanMeetingStatus.SCHEDULED,
                                com.restless.fanmeeting.domain.FanMeetingStatus.OPEN)
               and e.id <> :excludedId
            """)
    boolean isOpenTimeTaken(@Param("opensAt") Instant opensAt, @Param("excludedId") long excludedId);

    @Query("""
            select e from FanMeetingEvent e
             where e.status <> com.restless.fanmeeting.domain.FanMeetingStatus.CANCELLED
               and ((:status is null and e.status in (
                       com.restless.fanmeeting.domain.FanMeetingStatus.SCHEDULED,
                       com.restless.fanmeeting.domain.FanMeetingStatus.OPEN))
                    or e.status = :status)
            """)
    Page<FanMeetingEvent> findPublic(
            @Param("status") FanMeetingStatus status, Pageable pageable);

    /** 행사를 공유 잠금(FOR SHARE)으로 읽는다. 응모·취소처럼 행사를 고치지 않고 붙잡기만 할 때. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select e from FanMeetingEvent e where e.id = :id")
    Optional<FanMeetingEvent> findByIdForShare(@Param("id") Long id);

    /** 행사를 배타 잠금(FOR UPDATE)으로 읽는다. 열기·마감처럼 행사를 고칠 때. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from FanMeetingEvent e where e.id = :id")
    Optional<FanMeetingEvent> findByIdForUpdate(@Param("id") Long id);

    /** 열 행사: 오픈 시각이 지났고 마감 시각은 아직. 놓친 행사는 따로 찾아 자리를 차지하지 않게 한다. */
    @Query("""
            select e.id from FanMeetingEvent e
             where e.status = :status and e.entryOpensAt <= :now and e.entryClosesAt > :now
             order by e.entryOpensAt
            """)
    List<Long> findIdsToOpen(@Param("status") FanMeetingStatus status, @Param("now") Instant now, Pageable limit);

    /** 열지 못한 채 마감 시각까지 지난 행사(FANMEETING_OPEN_MISSED). */
    @Query("""
            select e.id from FanMeetingEvent e
             where e.status = :status and e.entryClosesAt <= :now
             order by e.entryClosesAt
            """)
    List<Long> findIdsOpenMissed(@Param("status") FanMeetingStatus status, @Param("now") Instant now, Pageable limit);

    /** 닫을 행사: OPEN이고 마감 시각이 지났다. */
    @Query("""
            select e.id from FanMeetingEvent e
             where e.status = :status and e.entryClosesAt <= :now
             order by e.entryClosesAt
            """)
    List<Long> findIdsToClose(@Param("status") FanMeetingStatus status, @Param("now") Instant now, Pageable limit);

    /** 승격·모집 완료를 볼 행사: 결제 진행 중. afterId 다음부터 id 순서로 이어서 읽는다. */
    @Query("select e.id from FanMeetingEvent e where e.status = :status and e.id > :afterId order by e.id")
    List<Long> findIdsByStatusAfter(@Param("status") FanMeetingStatus status, @Param("afterId") Long afterId,
                                    Pageable limit);
}
