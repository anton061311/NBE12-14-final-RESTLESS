package com.restless.auction.infrastructure;

import com.restless.auction.domain.AuctionImage;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuctionImageRepository extends JpaRepository<AuctionImage, Long> {

    Optional<AuctionImage> findByAuctionIdAndDisplayOrder(Long auctionId, int displayOrder);

    /** 목록 한 페이지의 대표 이미지를 한 번에 읽는다. */
    List<AuctionImage> findByAuctionIdInAndDisplayOrder(Collection<Long> auctionIds, int displayOrder);

    /** 경매를 지우기 전에 읽는다. 잠그지 않고 읽은 뒤 PK로 지워, 없는 행의 빈 구간을 잠그지 않는다 (AGENTS.md L-07). */
    List<AuctionImage> findByAuctionId(Long auctionId);
}
