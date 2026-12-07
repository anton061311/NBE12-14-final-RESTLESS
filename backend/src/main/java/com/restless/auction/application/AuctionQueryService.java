package com.restless.auction.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.restless.auction.domain.Auction;
import com.restless.auction.domain.AuctionImage;
import com.restless.auction.domain.AuctionResult;
import com.restless.auction.domain.AuctionResultType;
import com.restless.auction.domain.AuctionStatus;
import com.restless.auction.domain.Bid;
import com.restless.auction.infrastructure.AuctionImageRepository;
import com.restless.auction.infrastructure.AuctionRepository;
import com.restless.auction.infrastructure.AuctionResultRepository;
import com.restless.auction.infrastructure.BidRepository;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.member.application.MemberService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 경매 목록·상세·결과·실시간 상태 조회. 잠그지 않는다. */
@Service
@RequiredArgsConstructor
public class AuctionQueryService {

    private final AuctionRepository auctions;
    private final AuctionImageRepository images;
    private final BidRepository bids;
    private final AuctionResultRepository results;
    private final MemberService memberService;
    private final Clock clock;

    @Transactional(readOnly = true)
    public AuctionPage list(AuctionStatus status, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, sortFor(status));
        Page<Auction> result = status == null ? auctions.findAll(pageable) : auctions.findByStatus(status, pageable);
        Map<Long, String> imageUrls = representativeImageUrls(result.map(Auction::getId).getContent());
        return new AuctionPage(result.map(a -> AuctionSummary.of(a, imageUrls.get(a.getId()))).getContent(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }

    @Transactional(readOnly = true)
    public AuctionDetail detail(Long auctionId) {
        Auction auction = auctions.findById(auctionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUCTION_NOT_FOUND));
        Bid highest = bids.findTopByAuctionIdOrderByBidSequenceDesc(auctionId).orElse(null);
        List<Long> userIds = new ArrayList<>(List.of(auction.getSellerUserId()));
        if (highest != null) {
            userIds.add(highest.getBidderUserId());
        }
        Map<Long, String> nicknames = memberService.nicknames(userIds);
        HighestBid highestBid = highest == null ? null
                : new HighestBid(nicknames.get(highest.getBidderUserId()), highest.getBidAmount(), highest.getAcceptedAt());
        return new AuctionDetail(auction.getId(), auction.getTitle(), auction.getItemName(), auction.getItemDescription(),
                nicknames.get(auction.getSellerUserId()), auction.getStatus(), auction.getStartingPriceAmount(),
                auction.getMinimumIncrementAmount(), highestBid,
                auction.minimumBidAmount(highest == null ? null : highest.getBidAmount()),
                auction.getStartsAt(), auction.getEndsAt(), auction.getExtensionDurationSeconds(),
                auction.getRevision(), clock.instant(),
                images.findByAuctionIdAndDisplayOrder(auctionId, AuctionImage.REPRESENTATIVE_ORDER)
                        .map(AuctionImage::getImageUrl).orElse(null));
    }

    private Map<Long, String> representativeImageUrls(List<Long> auctionIds) {
        Map<Long, String> urls = new HashMap<>();
        if (auctionIds.isEmpty()) {
            return urls;
        }
        for (AuctionImage image : images.findByAuctionIdInAndDisplayOrder(auctionIds, AuctionImage.REPRESENTATIVE_ORDER)) {
            urls.put(image.getAuctionId(), image.getImageUrl());
        }
        return urls;
    }

    /** 잠금 전 입찰 사전 확인용 최소 상태. API 응답에는 사용하지 않는다. */
    @Transactional(readOnly = true)
    public Optional<BidPrecheckState> bidPrecheckState(Long auctionId) {
        Auction auction = auctions.findById(auctionId).orElse(null);
        if (auction == null) {
            return Optional.empty();
        }
        Bid highest = bids.findTopByAuctionIdOrderByBidSequenceDesc(auctionId).orElse(null);
        return Optional.of(new BidPrecheckState(auction.getStatus(), auction.getSellerUserId(),
                highest == null ? null : highest.getBidderUserId(),
                auction.minimumBidAmount(highest == null ? null : highest.getBidAmount()),
                auction.getStartsAt(), auction.getEndsAt()));
    }

    /**
     * 경매별 현재 revision. 커밋된 값만 읽는다. 없는 경매(삭제됨)는 결과에 없다.
     * 실시간 전달이 다른 서버의 변경을 찾는 데 쓴다 (ADR-0007).
     */
    @Transactional(readOnly = true)
    public Map<Long, Long> revisions(Collection<Long> auctionIds) {
        Map<Long, Long> revisions = new HashMap<>();
        if (auctionIds.isEmpty()) {
            return revisions;
        }
        for (AuctionRepository.AuctionRevision row : auctions.findRevisions(auctionIds)) {
            revisions.put(row.getAuctionId(), row.getRevision());
        }
        return revisions;
    }

    /**
     * 종료 결과. 결과는 종료할 때 한 번 만들어지고 바뀌지 않는다.
     * 경매가 없으면 {@code AUCTION_NOT_FOUND}, 아직 종료되지 않았으면 {@code AUCTION_RESULT_NOT_FOUND}.
     */
    @Transactional(readOnly = true)
    public AuctionResultView result(Long auctionId) {
        if (!auctions.existsById(auctionId)) {
            throw new BusinessException(ErrorCode.AUCTION_NOT_FOUND);
        }
        AuctionResult result = results.findById(auctionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUCTION_RESULT_NOT_FOUND));
        if (result.getResultType() == AuctionResultType.UNSOLD) {
            return new AuctionResultView(auctionId, AuctionResultType.UNSOLD, null, null, result.getFinalizedAt());
        }
        Bid winning = bids.findById(result.getWinningBidId())
                .orElseThrow(() -> new IllegalStateException("낙찰 입찰이 없습니다. auctionId=" + auctionId));
        String nickname = memberService.nicknames(List.of(winning.getBidderUserId())).get(winning.getBidderUserId());
        return new AuctionResultView(auctionId, AuctionResultType.SOLD, nickname, winning.getBidAmount(),
                result.getFinalizedAt());
    }

    /**
     * 실시간 스트림으로 보낼 최신 상태. 커밋된 데이터만 읽는다. 경매가 삭제됐으면 비어 있다.
     * 종료됐으면 결과를 함께 담는다 (낙찰이면 낙찰자 닉네임과 금액).
     */
    @Transactional(readOnly = true)
    public Optional<AuctionSnapshot> snapshot(Long auctionId) {
        Auction auction = auctions.findById(auctionId).orElse(null);
        if (auction == null) {
            return Optional.empty();
        }
        Bid highest = bids.findTopByAuctionIdOrderByBidSequenceDesc(auctionId).orElse(null);
        AuctionResult result = auction.getStatus() == AuctionStatus.CLOSED
                ? results.findById(auctionId).orElse(null) : null;
        String highestNickname = highest == null ? null
                : memberService.nicknames(List.of(highest.getBidderUserId())).get(highest.getBidderUserId());
        HighestBid highestBid = highest == null ? null
                : new HighestBid(highestNickname, highest.getBidAmount(), highest.getAcceptedAt());
        return Optional.of(new AuctionSnapshot(auction.getId(), auction.getStatus(), auction.getRevision(), highestBid,
                auction.minimumBidAmount(highest == null ? null : highest.getBidAmount()), auction.getEndsAt(),
                resultView(result, highest, highestNickname)));
    }

    /** 낙찰 입찰은 종료 시점의 최고 입찰이다 (INV-AU-13). 종료 뒤에는 입찰이 더 들어오지 않는다. */
    private static ResultView resultView(AuctionResult result, Bid highest, String highestNickname) {
        if (result == null) {
            return null;
        }
        if (result.getResultType() == AuctionResultType.UNSOLD) {
            return new ResultView(AuctionResultType.UNSOLD, null, null);
        }
        if (highest == null || !highest.getId().equals(result.getWinningBidId())) {
            throw new IllegalStateException("낙찰 입찰이 최고 입찰과 다릅니다. auctionId=" + result.getAuctionId());
        }
        return new ResultView(AuctionResultType.SOLD, highestNickname, highest.getBidAmount());
    }

    /** 진행 중은 곧 끝나는 순, 예정은 곧 시작하는 순, 종료와 전체는 최근 순. */
    private static Sort sortFor(AuctionStatus status) {
        if (status == AuctionStatus.OPEN) return Sort.by("endsAt").ascending().and(Sort.by("id"));
        if (status == AuctionStatus.SCHEDULED) return Sort.by("startsAt").ascending().and(Sort.by("id"));
        if (status == AuctionStatus.CLOSED) return Sort.by("endsAt").descending().and(Sort.by("id").descending());
        return Sort.by("id").descending();
    }

    public record AuctionPage(List<AuctionSummary> items, int page, int size, long totalElements, int totalPages) {
    }

    /** imageUrl은 대표 이미지(display_order 0) URL이고, 없으면 null이다. */
    public record AuctionSummary(Long auctionId, String title, String itemName, AuctionStatus status,
                                 long startingPriceAmount, Instant startsAt, Instant endsAt, String imageUrl) {
        static AuctionSummary of(Auction a, String imageUrl) {
            return new AuctionSummary(a.getId(), a.getTitle(), a.getItemName(), a.getStatus(),
                    a.getStartingPriceAmount(), a.getStartsAt(), a.getEndsAt(), imageUrl);
        }
    }

    public record HighestBid(String nickname, long amount, Instant acceptedAt) {
    }

    public record AuctionDetail(Long auctionId, String title, String itemName, String itemDescription,
                                String sellerNickname, AuctionStatus status, long startingPriceAmount,
                                long minimumIncrementAmount, HighestBid highestBid, long minimumBidAmount,
                                Instant startsAt, Instant endsAt, int extensionDurationSeconds, long revision,
                                Instant serverTime, String imageUrl) {
        public AuctionDetail withServerTime(Instant currentTime) {
            return new AuctionDetail(auctionId, title, itemName, itemDescription, sellerNickname, status,
                    startingPriceAmount, minimumIncrementAmount, highestBid, minimumBidAmount, startsAt, endsAt,
                    extensionDurationSeconds, revision, currentTime, imageUrl);
        }
    }

    public record BidPrecheckState(AuctionStatus status, Long sellerUserId, Long highestBidderUserId,
                                   long minimumBidAmount, Instant startsAt, Instant endsAt) {
    }

    /** 실시간 스트림 메시지. revision이 SSE 이벤트 id가 된다. */
    public record AuctionSnapshot(Long auctionId, AuctionStatus status, long revision, HighestBid highestBid,
                                  long minimumBidAmount, Instant endsAt, ResultView result) {
    }

    /** 결과 조회 응답. 유찰이면 낙찰자와 금액을 빼고 보낸다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuctionResultView(Long auctionId, AuctionResultType type, String winnerNickname, Long amount,
                                    Instant finalizedAt) {
    }

    /** 종료 결과. 유찰이면 type만 보낸다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResultView(AuctionResultType type, String winnerNickname, Long amount) {
    }
}
