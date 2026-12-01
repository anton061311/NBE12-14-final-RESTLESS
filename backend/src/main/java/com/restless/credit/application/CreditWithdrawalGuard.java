package com.restless.credit.application;

import com.restless.credit.domain.CreditChargeStatus;
import com.restless.credit.infrastructure.CreditChargeRepository;
import com.restless.member.application.WithdrawalGuard;
import com.restless.payment.application.PaymentLookup;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 묶인 크레딧이 있거나 충전 결제·환불이 끝나지 않은 회원은 탈퇴할 수 없다 (policy.md 7.5절). */
@Component
@RequiredArgsConstructor
public class CreditWithdrawalGuard implements WithdrawalGuard {
    private static final Set<String> UNRESOLVED_PAYMENT_STATUSES =
            Set.of("PROCESSING", "UNKNOWN", "CANCEL_PENDING", "CANCEL_UNKNOWN");

    private final CreditWalletService wallets;
    private final CreditChargeRepository charges;
    private final PaymentLookup payments;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasActiveParticipation(Long userId) {
        // 회원 행을 바꾸기 전에 지갑을 PK로 먼저 잠근다. 입찰의 지갑 → 회원 FK 순서와 맞춘다.
        if (wallets.hasReservedForWithdrawal(userId)) return true;
        if (charges.existsByUserIdAndStatus(userId, CreditChargeStatus.REFUND_PENDING)) return true;
        return charges.findIdsByUserId(userId).stream()
                .map(chargeId -> payments.latest("CREDIT_CHARGE", chargeId, userId))
                .flatMap(java.util.Optional::stream)
                .anyMatch(payment -> UNRESOLVED_PAYMENT_STATUSES.contains(payment.status()));
    }
}
