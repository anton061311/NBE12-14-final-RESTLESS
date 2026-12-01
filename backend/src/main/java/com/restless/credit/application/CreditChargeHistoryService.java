package com.restless.credit.application;

import com.restless.credit.domain.CreditCharge;
import com.restless.credit.domain.CreditChargeStatus;
import com.restless.credit.infrastructure.CreditChargeRepository;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CreditChargeHistoryService {
    private final CreditChargeRepository charges;
    private final CreditWalletService wallets;

    @Transactional(readOnly = true)
    public ChargePage history(Long userId, int page, int size) {
        Page<CreditCharge> rows = charges.findByUserIdAndStatusIn(userId,
                List.of(CreditChargeStatus.PAID, CreditChargeStatus.REFUND_PENDING, CreditChargeStatus.REFUNDED),
                PageRequest.of(page, size, Sort.by(Sort.Order.desc("paidAt"), Sort.Order.desc("id"))));
        long available = wallets.availableAmount(userId);
        List<ChargeItem> items = rows.getContent().stream().map(c -> {
            String reason = switch (c.getStatus()) {
                case PAID -> available < c.getAmount() ? "CREDIT_ALREADY_USED" : null;
                case REFUND_PENDING -> "REFUND_IN_PROGRESS";
                case REFUNDED -> "ALREADY_REFUNDED";
                case READY -> throw new IllegalStateException("READY charges are excluded");
            };
            return new ChargeItem(c.getId(), c.getPaidPaymentId(), c.getAmount(), c.getStatus().name(),
                    c.getPaidAt(), reason == null, reason);
        }).toList();
        return new ChargePage(items, rows.getNumber(), rows.getSize(), rows.getTotalElements(), rows.getTotalPages());
    }

    public record ChargeItem(Long chargeId, Long paymentId, long amount, String status, Instant paidAt,
                             boolean refundable, String notRefundableReason) {}
    public record ChargePage(List<ChargeItem> items, int page, int size, long totalElements, int totalPages) {}
}
