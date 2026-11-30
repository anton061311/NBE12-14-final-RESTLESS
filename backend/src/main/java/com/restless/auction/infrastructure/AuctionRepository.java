package com.restless.auction.infrastructure;

import com.restless.auction.domain.Auction;
import com.restless.auction.domain.AuctionStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AuctionRepository extends JpaRepository<Auction, Long> {

    /** 경매 행을 잠근다. 수정·삭제·입찰·종료는 이 조회로 시작한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Auction a where a.id = :id")
    Optional<Auction> findByIdForUpdate(@Param("id") Long id);

    /**
     * 경매 행을 잠그되, 다른 트랜잭션(다른 서버의 스케줄러, 입찰)이 잡고 있으면 기다리지 않고 비어서 돌아온다.
     * 스케줄러의 시작·종료가 쓴다. 건너뛴 경매는 다음 주기에 다시 본다.
     */
    @Query(value = "SELECT * FROM auctions WHERE auction_id = :id FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<Auction> findByIdForUpdateSkipLocked(@Param("id") Long id);

    Page<Auction> findByStatus(AuctionStatus status, Pageable pageable);

    boolean existsBySellerUserIdAndStatusIn(Long sellerUserId, Collection<AuctionStatus> statuses);

    @Query("select a.title from Auction a where a.id = :auctionId")
    Optional<String> findTitleById(@Param("auctionId") Long auctionId);

    /**
     * 경매별 revision. 서버가 여러 대일 때 다른 서버가 바꾼 경매를 찾는 데 쓴다 (ADR-0007).
     * 기본 키 조회이고 잠그지 않는다. 없는 경매(삭제됨)는 결과에 없다.
     */
    @Query("select a.id as auctionId, a.revision as revision from Auction a where a.id in :ids")
    List<AuctionRevision> findRevisions(@Param("ids") Collection<Long> ids);

    interface AuctionRevision {
        Long getAuctionId();

        long getRevision();
    }

    /** 시작 시각이 지난 예정 경매. 인덱스 (status, starts_at). */
    @Query("select a.id from Auction a where a.status = :status and a.startsAt <= :now order by a.startsAt")
    List<Long> findIdsToOpen(@Param("status") AuctionStatus status, @Param("now") Instant now, Pageable limit);

    /** 종료 시각이 지났는데 아직 종료되지 않은 경매. 인덱스 (status, ends_at). */
    @Query("select a.id from Auction a where a.status in :statuses and a.endsAt <= :now order by a.endsAt")
    List<Long> findIdsToClose(@Param("statuses") Collection<AuctionStatus> statuses, @Param("now") Instant now,
                              Pageable limit);
}
