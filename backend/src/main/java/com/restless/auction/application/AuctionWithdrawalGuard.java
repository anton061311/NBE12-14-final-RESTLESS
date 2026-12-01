package com.restless.auction.application;

import com.restless.auction.domain.AuctionStatus;
import com.restless.auction.infrastructure.AuctionRepository;
import com.restless.member.application.WithdrawalGuard;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 예정이거나 진행 중인 경매의 판매자는 탈퇴할 수 없다 (policy.md 7.5절). 최고 입찰자는 크레딧 Guard가 묶인 크레딧으로 막는다. */
@Component
@RequiredArgsConstructor
public class AuctionWithdrawalGuard implements WithdrawalGuard {
    private final AuctionRepository auctions;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasActiveParticipation(Long userId) {
        return auctions.existsBySellerUserIdAndStatusIn(userId, List.of(AuctionStatus.SCHEDULED, AuctionStatus.OPEN));
    }
}
