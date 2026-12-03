package com.restless.payment.application;

import com.restless.payment.domain.PayableType;
import com.restless.payment.domain.PaymentStatus;
import java.time.Instant;

/** 운영 확인 최초 등록의 후속 알림용. 핵심 상태 반영은 이벤트에 맡기지 않는다. */
public record PaymentOperationReviewRegisteredEvent(Long paymentId, PayableType payableType,
        Long payableId, PaymentStatus status, Instant occurredAt) {}
