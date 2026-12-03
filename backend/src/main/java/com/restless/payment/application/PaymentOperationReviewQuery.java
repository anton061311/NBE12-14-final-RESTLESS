package com.restless.payment.application;

import com.restless.payment.domain.PayableType;
import com.restless.payment.domain.PaymentStatus;
import com.restless.payment.infrastructure.PaymentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PaymentOperationReviewQuery {
    private final PaymentRepository payments;

    public Reviews list(int page, int size) {
        var result = payments.findByOperationReviewOpenAtIsNotNullOrderByOperationReviewOpenAtAscIdAsc(
                PageRequest.of(page, size));
        var items = result.getContent().stream().map(p -> new Review(
                p.getId(), p.getPayableType(), p.getPayableId(), p.getStatus(),
                p.getApprovalStartedAt(), p.getUnknownSinceAt(), p.getOperationReviewAt())).toList();
        return new Reviews(items, page, size, result.getTotalElements());
    }

    public record Review(Long paymentId, PayableType payableType, Long payableId, PaymentStatus status,
                         Instant approvalStartedAt, Instant unknownSinceAt, Instant registeredAt) {}
    public record Reviews(List<Review> items, int page, int size, long totalElements) {}
}
