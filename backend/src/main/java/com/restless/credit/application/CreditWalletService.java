package com.restless.credit.application;

import com.restless.credit.domain.CreditHold;
import com.restless.credit.domain.CreditHoldStatus;
import com.restless.credit.domain.CreditTransaction;
import com.restless.credit.domain.CreditTransactionType;
import com.restless.credit.domain.CreditWallet;
import com.restless.credit.infrastructure.CreditHoldRepository;
import com.restless.credit.infrastructure.CreditTransactionRepository;
import com.restless.credit.infrastructure.CreditWalletRepository;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 크레딧 지갑: 지급, 확보, 해제, 차감 (docs/domains/auction/transactions.md).
 *
 * <p>확보, 해제, 차감은 입찰·종료 트랜잭션 안에서 불린다({@link Propagation#MANDATORY}).
 * 호출하는 쪽은 경매 행을 먼저 잠그고, 지갑이 둘 이상이면 {@link #lockWallets}로 지갑 ID 오름차순으로 잠근다.
 * 모든 변동은 같은 트랜잭션에서 {@code credit_transactions}에 한 건씩 기록한다 (INV-AU-14, 15).
 */
@Service
@RequiredArgsConstructor
public class CreditWalletService {

    private final CreditWalletRepository wallets;
    private final CreditHoldRepository holds;
    private final CreditTransactionRepository transactions;
    private final Clock clock;

    /** 내 지갑. 지갑이 없으면 모두 0이다. */
    @Transactional(readOnly = true)
    public WalletView getWallet(Long userId) {
        return wallets.findByUserId(userId).map(WalletView::of).orElse(WalletView.EMPTY);
    }

    /** 환불 가능 여부를 보여주기 위한 조회이며 지갑을 한 번만 읽는다. */
    @Transactional(readOnly = true)
    public long availableAmount(Long userId) {
        return wallets.findByUserId(userId).map(CreditWallet::availableAmount).orElse(0L);
    }

    /** 환불 가능액을 확인하고 차감한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean refund(Long userId, Long chargeId, int attempt, long amount, Instant now) {
        CreditWallet wallet = lockWallet(userId).orElseThrow();
        if (!wallet.refund(amount, now)) return false;
        transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.REFUND,
                -amount, 0, "REFUND:" + chargeId + ":" + attempt, now));
        return true;
    }

    /**
     * 승인된 충전의 크레딧을 지급한다 (#316). 결제 결과 트랜잭션 안에서만 실행한다(L-02와 같은 이유로 MANDATORY).
     * 지갑이 없으면 만든다. 내역의 operation_key {@code CHARGE:<충전 주문 ID>}가 UNIQUE라 같은 충전은 한 번만 지급된다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void charge(Long userId, Long creditChargeId, long amount, Instant now) {
        if (!hasWallet(userId)) {
            wallets.insertIfAbsent(userId, LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        }
        CreditWallet wallet = lockWallet(userId).orElseThrow();
        wallet.grant(amount, now);
        transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.CHARGE,
                amount, 0, "CHARGE:" + creditChargeId, now));
    }

    /** PG가 환불을 거절하면 차감액을 복구한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void revertRefund(Long userId, Long chargeId, int attempt, long amount, Instant now) {
        CreditWallet wallet = lockWallet(userId).orElseThrow();
        wallet.grant(amount, now);
        transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.REFUND_REVERT,
                amount, 0, "REFUND_REVERT:" + chargeId + ":" + attempt, now));
    }

    /** 낙찰 대금을 판매자에게 지급한다. TX-AU-4 종료 트랜잭션 안에서 양 지갑 잠금 뒤 호출한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void paySale(Long sellerUserId, Long auctionId, long amount, Instant now) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        CreditWallet wallet = lockWallet(sellerUserId).orElseThrow();
        wallet.grant(amount, now);
        transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.SALE,
                amount, 0, "SALE:" + auctionId, now));
    }

    /**
     * 여러 회원의 지갑을 지갑 ID 오름차순으로 잠근다. 지갑이 없는 회원은 건너뛴다.
     * 입찰은 새 입찰자와 이전 최고 입찰자의 지갑을 이 메서드로 먼저 잠근다 (데드락 방지).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockWallets(Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        for (Long walletId : wallets.findIdsByUserIdIn(userIds)) {
            wallets.findByIdForUpdate(walletId).orElseThrow();
        }
    }

    /** 지갑 ID만 조회해 이미 있는 지갑은 생성 UPSERT로 잠그지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasWallet(Long userId) {
        return !wallets.findIdsByUserIdIn(Set.of(userId)).isEmpty();
    }

    /** 지갑 ID를 먼저 확인해 모든 변경 경로가 PK 기준으로 잠그도록 한다. */
    private Optional<CreditWallet> lockWallet(Long userId) {
        var ids = wallets.findIdsByUserIdIn(Set.of(userId));
        if (!ids.isEmpty()) {
            return wallets.findByIdForUpdate(ids.get(0));
        }
        return wallets.findByUserIdForUpdate(userId);
    }

    /**
     * 탈퇴 Guard가 회원 행을 바꾸기 전에 지갑을 PK로 잠근다. 입찰은 지갑 잠금 후 회원 FK를 쓰므로
     * 같은 순서를 유지해 탈퇴와 입찰 사이의 잠금 교착을 막는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasReservedForWithdrawal(Long userId) {
        return lockWallet(userId).map(wallet -> wallet.getReservedAmount() > 0).orElse(false);
    }

    /** 탈퇴와 같은 트랜잭션에서 잔액을 소멸하고 원장을 기록한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void forfeitOnWithdrawal(Long userId, Instant now) {
        Optional<CreditWallet> found = lockWallet(userId);
        if (found.isEmpty()) return;
        CreditWallet wallet = found.get();
        long amount = wallet.forfeit(now);
        if (amount > 0) {
            transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.FORFEIT,
                    -amount, 0, "FORFEIT:" + wallet.getId(), now));
        }
    }

    /** 모의 출금액을 차감하고 WITHDRAW 원장을 기록한다. 출금 행과 같은 트랜잭션에서 호출한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long withdraw(Long userId, Long withdrawalId, long amount, Instant now) {
        CreditWallet wallet = lockWallet(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CREDIT_INSUFFICIENT));
        wallet.withdraw(amount, now);
        transactions.save(CreditTransaction.record(wallet, null, CreditTransactionType.WITHDRAW,
                -amount, 0, "WITHDRAW:" + withdrawalId, now));
        return wallet.availableAmount();
    }

    /** 존재 확인 뒤 지갑이 없을 때만 만든다. 경쟁 생성은 UNIQUE(user_id)로 직렬화된다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void createWalletIfAbsent(Long userId, Instant now) {
        wallets.insertIfAbsent(userId, LocalDateTime.ofInstant(now, ZoneOffset.UTC));
    }

    /**
     * 입찰 금액을 묶는다. 사용 가능 크레딧이 부족하거나 지갑이 없으면 CREDIT_INSUFFICIENT.
     *
     * @return 만든 확보
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditHold hold(Long userId, Long auctionBidId, long amount) {
        Instant now = clock.instant();
        CreditWallet wallet = lockWallet(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CREDIT_INSUFFICIENT));
        wallet.reserve(amount, now);
        CreditHold hold = holds.save(CreditHold.held(wallet.getId(), auctionBidId, amount, now));
        transactions.save(CreditTransaction.record(wallet, hold.getId(), CreditTransactionType.HOLD,
                0, amount, "HOLD:" + auctionBidId, now));
        return hold;
    }

    /** 추월된 입찰의 확보를 푼다. 이미 RELEASED면 아무것도 하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(Long auctionBidId) {
        CreditHold hold = holds.findByAuctionBidId(auctionBidId).orElseThrow();
        if (hold.getStatus() == CreditHoldStatus.RELEASED) {
            return;
        }
        Instant now = clock.instant();
        CreditWallet wallet = wallets.findByIdForUpdate(hold.getCreditWalletId()).orElseThrow();
        hold.release(now);
        wallet.release(hold.getHeldAmount(), now);
        transactions.save(CreditTransaction.record(wallet, hold.getId(), CreditTransactionType.RELEASE,
                0, -hold.getHeldAmount(), "RELEASE:" + hold.getId(), now));
    }

    /** 낙찰된 입찰의 확보를 보유액에서 차감한다. 이미 CAPTURED면 아무것도 하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void capture(Long auctionBidId) {
        CreditHold hold = holds.findByAuctionBidId(auctionBidId).orElseThrow();
        capture(auctionBidId, hold.getHeldAmount());
    }

    /** 확보된 금액이 입찰 금액과 일치하는지 확인한 뒤 낙찰자의 크레딧을 차감한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void capture(Long auctionBidId, long expectedAmount) {
        CreditHold hold = holds.findByAuctionBidId(auctionBidId).orElseThrow();
        if (hold.getHeldAmount() != expectedAmount) {
            throw new IllegalStateException("Winning bid amount does not match its credit hold");
        }
        if (hold.getStatus() == CreditHoldStatus.CAPTURED) {
            return;
        }
        Instant now = clock.instant();
        CreditWallet wallet = wallets.findByIdForUpdate(hold.getCreditWalletId()).orElseThrow();
        hold.capture(now);
        wallet.capture(hold.getHeldAmount(), now);
        transactions.save(CreditTransaction.record(wallet, hold.getId(), CreditTransactionType.CAPTURE,
                -hold.getHeldAmount(), -hold.getHeldAmount(), "CAPTURE:" + hold.getId(), now));
    }

    public record WalletView(long balanceAmount, long reservedAmount, long availableAmount) {
        static final WalletView EMPTY = new WalletView(0, 0, 0);

        static WalletView of(CreditWallet wallet) {
            return new WalletView(wallet.getBalanceAmount(), wallet.getReservedAmount(), wallet.availableAmount());
        }
    }
}
