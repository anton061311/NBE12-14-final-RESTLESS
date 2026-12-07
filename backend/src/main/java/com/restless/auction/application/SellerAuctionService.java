package com.restless.auction.application;

import com.restless.auction.domain.Auction;
import com.restless.auction.domain.Auction.Terms;
import com.restless.auction.domain.AuctionImage;
import com.restless.auction.infrastructure.AuctionImageRepository;
import com.restless.auction.infrastructure.AuctionRepository;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.common.validation.ImageUrlValidator;
import com.restless.member.application.MemberService;
import com.restless.member.domain.MemberRole;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 주최자의 경매 등록, 수정, 삭제 (TX-AU-5).
 *
 * <p>역할(ORGANIZER, ADMIN)은 Security가 먼저 막고, 여기서는 본인 경매인지와 시작 전인지를 확인한다.
 * ADMIN은 다른 주최자의 경매도 수정·삭제할 수 있다.
 */
@Service
@RequiredArgsConstructor
public class SellerAuctionService {

    private final AuctionRepository auctions;
    private final AuctionImageRepository images;
    private final MemberService memberService;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final AuctionScheduleGuard scheduleGuard;

    /** imageUrl은 대표 이미지 URL이다. null이나 빈 문자열이면 이미지 없이 등록한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long create(Long sellerUserId, Terms terms, String imageUrl) {
        scheduleGuard.lock();
        scheduleGuard.validate(terms.startsAt(), terms.endsAt(), null);
        String url = requireImageUrl(imageUrl);
        Instant now = clock.instant();
        Long auctionId = auctions.save(Auction.schedule(sellerUserId, terms, now)).getId();
        if (url != null) {
            images.save(AuctionImage.representative(auctionId, url, now));
        }
        return auctionId;
    }

    /** 수정은 모든 항목을 다시 받는다. imageUrl이 null이나 빈 문자열이면 대표 이미지를 지운다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long update(Long userId, Long auctionId, Terms terms, String imageUrl) {
        scheduleGuard.lock();
        String url = requireImageUrl(imageUrl);
        Auction auction = lockOwned(userId, auctionId);
        if (!auction.getStartsAt().equals(terms.startsAt()) || !auction.getEndsAt().equals(terms.endsAt())) {
            scheduleGuard.validate(terms.startsAt(), terms.endsAt(), auctionId);
        }
        // 잠금을 얻은 뒤에 시각을 읽는다. 먼저 읽으면 잠금을 기다리는 사이 시작된 경매를 "시작 전"으로 본다.
        Instant now = clock.instant();
        auction.update(terms, now);
        replaceImage(auctionId, url, now);
        // 시작 전 화면을 보던 회원에게 바뀐 시작가·종료 시각을 보낸다.
        events.publishEvent(new AuctionChangedEvent(auctionId, auction.getRevision()));
        return auction.getId();
    }

    @Transactional
    public void delete(Long userId, Long auctionId) {
        Auction auction = lockOwned(userId, auctionId);
        // 잠금을 얻은 뒤에 시각을 읽는다. 먼저 읽으면 잠금을 기다리는 사이 시작된 경매를 "시작 전"으로 본다.
        Instant now = clock.instant();
        auction.requireNotStarted(now);
        // auction_images가 auctions를 FK로 가리키므로 이미지 행을 먼저 바로 지운다. 이미지가 없으면 쿼리를 보내지 않는다.
        images.deleteAllInBatch(images.findByAuctionId(auctionId));
        auctions.delete(auction);
        // 실시간 전달 쪽은 경매가 없는 것을 보고 연결을 닫는다.
        events.publishEvent(new AuctionChangedEvent(auctionId, auction.getRevision()));
    }

    /** 경매 행 잠금 안에서 부른다. (auction_id, display_order) UNIQUE와 경매 행 잠금이 대표 이미지를 하나로 지킨다. */
    private void replaceImage(Long auctionId, String url, Instant now) {
        AuctionImage current = images.findByAuctionIdAndDisplayOrder(auctionId, AuctionImage.REPRESENTATIVE_ORDER)
                .orElse(null);
        if (url == null) {
            if (current != null) images.delete(current);
        } else if (current == null) {
            images.save(AuctionImage.representative(auctionId, url, now));
        } else {
            current.changeImageUrl(url);
        }
    }

    private static String requireImageUrl(String imageUrl) {
        if (!ImageUrlValidator.isAllowed(imageUrl)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "이미지 URL은 500자 이하의 https:// 주소이거나 /로 시작하는 경로여야 합니다.");
        }
        return ImageUrlValidator.normalize(imageUrl);
    }

    /** 경매 행을 잠그고 본인(또는 ADMIN)인지 확인한다. 시작 여부는 잠금 뒤에 호출한 쪽이 확인한다. */
    private Auction lockOwned(Long userId, Long auctionId) {
        Auction auction = auctions.findByIdForUpdate(auctionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUCTION_NOT_FOUND));
        if (!auction.isSeller(userId) && memberService.getActive(userId).getRole() != MemberRole.ADMIN) {
            throw new BusinessException(ErrorCode.AUCTION_FORBIDDEN);
        }
        return auction;
    }
}
